import { ApiError } from "./http";
import { MAX_QUEUED_BYTES, MAX_QUEUED_FRAMES, MAX_REMEMBERED_KEYS, PAGE_FRAMES } from "./limits";

export interface QueuedFrame {
  cursor: number;
  frame: ArrayBuffer;
}

interface Counters extends Record<string, SqlStorageValue> {
  last: number;
  served: number;
  acked: number;
  lost: number;
  losses: number;
}

/**
 * Queues of one group, one per recipient. Cursors of a recipient only grow, also after its removal and return, so an
 * old cursor never points to a newer frame. Every method is synchronous: nothing runs in between.
 */
export class Mailboxes {
  constructor(private readonly sql: SqlStorage) {}

  static createTables(sql: SqlStorage): void {
    sql.exec(`
      CREATE TABLE mailbox (
        device TEXT PRIMARY KEY,
        last INTEGER NOT NULL DEFAULT 0,    -- newest cursor
        served INTEGER NOT NULL DEFAULT 0,  -- newest cursor the device was given
        acked INTEGER NOT NULL DEFAULT 0,   -- newest cursor the device has stored
        lost INTEGER NOT NULL DEFAULT 0,    -- newest cursor dropped without a receipt
        losses INTEGER NOT NULL DEFAULT 0   -- how many times something was dropped
      ) WITHOUT ROWID;
      CREATE TABLE frame (
        recipient TEXT NOT NULL,
        cursor INTEGER NOT NULL,
        sender TEXT NOT NULL,
        expires INTEGER NOT NULL,
        bytes BLOB NOT NULL,
        PRIMARY KEY (recipient, cursor)
      );
      CREATE INDEX frame_expires ON frame (expires);
      CREATE TABLE accepted (
        number INTEGER PRIMARY KEY AUTOINCREMENT,
        sender TEXT NOT NULL,
        recipient TEXT NOT NULL,
        key TEXT NOT NULL,
        hash TEXT NOT NULL,
        expires INTEGER NOT NULL,
        UNIQUE (sender, recipient, key)
      );
      CREATE INDEX accepted_order ON accepted (sender, recipient, number);
      CREATE INDEX accepted_expires ON accepted (expires);
    `);
  }

  open(device: string): void {
    this.sql.exec("INSERT OR IGNORE INTO mailbox (device) VALUES (?)", device);
  }

  /** Does nothing when the same frame was accepted before, also when the recipient has already taken it. */
  put(sender: string, recipient: string, key: string, hash: string, expires: number, bytes: ArrayBuffer): void {
    const earlier = this.sql
      .exec<{ hash: string }>(
        "SELECT hash FROM accepted WHERE sender = ? AND recipient = ? AND key = ?",
        sender,
        recipient,
        key,
      )
      .toArray()[0];
    if (earlier !== undefined) {
      if (earlier.hash !== hash) throw new ApiError(409, "KEY_REUSED");
      return;
    }
    this.makeRoom(sender, recipient, bytes.byteLength);
    const { last } = this.sql
      .exec<{ last: number }>("UPDATE mailbox SET last = last + 1 WHERE device = ? RETURNING last", recipient)
      .one();
    this.sql.exec("INSERT INTO frame VALUES (?, ?, ?, ?, ?)", recipient, last, sender, expires, bytes);
    this.sql.exec(
      "INSERT INTO accepted (sender, recipient, key, hash, expires) VALUES (?, ?, ?, ?, ?)",
      sender,
      recipient,
      key,
      hash,
      expires,
    );
    this.sql.exec(
      `DELETE FROM accepted WHERE sender = ? AND recipient = ? AND number <=
        (SELECT number FROM accepted WHERE sender = ? AND recipient = ? ORDER BY number DESC LIMIT 1 OFFSET ?)`,
      sender,
      recipient,
      sender,
      recipient,
      MAX_REMEMBERED_KEYS,
    );
  }

  /**
   * Refuses when the device would miss a frame without knowing it. The device then writes down that it has to compare
   * its whole state, continues from `resumeAfter` and names the number of losses it knows of in [resynced]. A loss that
   * happens later changes the number, so it is never hidden. At worst the device compares once more than necessary.
   */
  requireNoGap(device: string, after: number, resynced: number): void {
    const { last, lost, losses } = this.counters(device);
    const isKnown = this.isKnown(device, after);
    if (isKnown && (lost <= after || resynced === losses)) return;
    const first = this.sql
      .exec<{ cursor: number | null }>("SELECT MIN(cursor) AS cursor FROM frame WHERE recipient = ?", device)
      .one().cursor;
    const beforeFirst = first === null ? last : first - 1;
    const resumeAfter = isKnown ? Math.max(after, beforeFirst) : beforeFirst;
    throw new ApiError(410, "RESYNC_REQUIRED", { losses, resumeAfter });
  }

  /**
   * The number of the losses when something was lost after the device had compared its state, or null. Such a device
   * gets its frames together with this number. If it had to compare first again and again, a broken station that keeps
   * losing frames would hold back a Stop of the phone.
   */
  newLosses(device: string, after: number, resynced: number): number | null {
    const { lost, losses } = this.counters(device);
    const isNew = resynced > 0 && resynced < losses && lost > after;
    return isNew && this.isKnown(device, after) ? losses : null;
  }

  page(device: string, after: number, limit = PAGE_FRAMES): QueuedFrame[] {
    const frames = this.sql
      .exec<{ cursor: number; bytes: ArrayBuffer }>(
        "SELECT cursor, bytes FROM frame WHERE recipient = ? AND cursor > ? ORDER BY cursor LIMIT ?",
        device,
        after,
        limit,
      )
      .toArray()
      .map((row) => ({ cursor: row.cursor, frame: row.bytes }));
    const newest = frames.at(-1)?.cursor;
    if (newest !== undefined) {
      this.sql.exec("UPDATE mailbox SET served = ? WHERE device = ? AND served < ?", newest, device, newest);
    }
    return frames;
  }

  acknowledged(device: string): number {
    return this.counters(device).acked;
  }

  /** The device has stored everything up to [cursor]. A cursor it was never given would hide a frame from it. */
  acknowledge(device: string, cursor: number): void {
    const { served, acked } = this.counters(device);
    if (cursor > served) throw new ApiError(409, "UNKNOWN_CURSOR");
    if (cursor <= acked) return;
    this.sql.exec("UPDATE mailbox SET acked = ? WHERE device = ?", cursor, device);
    this.sql.exec("DELETE FROM frame WHERE recipient = ? AND cursor <= ?", device, cursor);
  }

  /** Frames up to [sent] that still wait for a receipt. */
  countWaiting(device: string, sent: number): number {
    return this.sql
      .exec<{ count: number }>(
        "SELECT COUNT(*) AS count FROM frame WHERE recipient = ? AND cursor <= ?",
        device,
        sent,
      )
      .one().count;
  }

  dropExpired(now: number): void {
    this.drop("expires <= ?", now);
    this.sql.exec("DELETE FROM accepted WHERE expires <= ?", now);
  }

  /** What was sent to or by a device whose access has ended. Its own frames must not act after that. */
  dropDevice(device: string): void {
    this.drop("recipient = ?", device);
    this.drop("sender = ?", device);
    this.sql.exec("DELETE FROM accepted WHERE sender = ? OR recipient = ?", device, device);
  }

  /** An accepted frame lives exactly as long as the memory of its key. */
  nextExpiry(): number | null {
    return this.sql.exec<{ at: number | null }>("SELECT MIN(expires) AS at FROM accepted").one().at;
  }

  private makeRoom(sender: string, recipient: string, size: number): void {
    const queued = this.sql
      .exec<{ cursor: number; size: number }>(
        "SELECT cursor, LENGTH(bytes) AS size FROM frame WHERE recipient = ? AND sender = ? ORDER BY cursor DESC",
        recipient,
        sender,
      )
      .toArray();
    let total = size;
    const newestToDrop = queued.find((frame, index) => {
      total += frame.size;
      return index + 2 > MAX_QUEUED_FRAMES || total > MAX_QUEUED_BYTES;
    });
    if (newestToDrop === undefined) return;
    this.drop("recipient = ? AND sender = ? AND cursor <= ?", recipient, sender, newestToDrop.cursor);
  }

  /** Deletes frames and remembers for each recipient that it has missed them. */
  private drop(condition: string, ...values: SqlStorageValue[]): void {
    const losses = this.sql
      .exec<{ recipient: string; cursor: number }>(
        `SELECT recipient, MAX(cursor) AS cursor FROM frame WHERE ${condition} GROUP BY recipient`,
        ...values,
      )
      .toArray();
    for (const { recipient, cursor } of losses) {
      this.sql.exec("UPDATE mailbox SET lost = MAX(lost, ?), losses = losses + 1 WHERE device = ?", cursor, recipient);
    }
    if (losses.length > 0) this.sql.exec(`DELETE FROM frame WHERE ${condition}`, ...values);
  }

  /** Whether the device can have everything up to [after] and nothing that it did not get. */
  private isKnown(device: string, after: number): boolean {
    const { last, served, acked } = this.counters(device);
    return after >= acked && after <= last && !this.hasFrame(device, served, after);
  }

  private hasFrame(device: string, after: number, upTo: number): boolean {
    return (
      this.sql
        .exec("SELECT 1 FROM frame WHERE recipient = ? AND cursor > ? AND cursor <= ? LIMIT 1", device, after, upTo)
        .toArray().length > 0
    );
  }

  private counters(device: string): Counters {
    return this.sql
      .exec<Counters>("SELECT last, served, acked, lost, losses FROM mailbox WHERE device = ?", device)
      .one();
  }
}
