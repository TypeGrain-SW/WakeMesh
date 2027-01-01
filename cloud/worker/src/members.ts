import { ApiError } from "./http";
import { MAX_SESSIONS_PER_DEVICE, SESSION_MS } from "./limits";
import type { Roster } from "./roster";

export interface GroupInfo extends Record<string, SqlStorageValue> {
  route: string;
  groupId: string;
  owner: string;
  epoch: number;
  documentHash: string;
  lastSeen: number;
  /** Signs the challenges, so that an unfinished sign-in leaves nothing in the storage. */
  challengeKey: ArrayBuffer;
}

/** The group, its current members and their sessions. Every method is synchronous, like in [Mailboxes]. */
export class Members {
  constructor(private readonly sql: SqlStorage) {}

  static createTables(sql: SqlStorage): void {
    sql.exec(`
      CREATE TABLE info (
        id INTEGER PRIMARY KEY CHECK (id = 1),
        route TEXT NOT NULL,
        groupId TEXT NOT NULL,
        owner TEXT NOT NULL,
        epoch INTEGER NOT NULL,
        documentHash TEXT NOT NULL,
        lastSeen INTEGER NOT NULL,
        challengeKey BLOB NOT NULL
      );
      CREATE TABLE member (device TEXT PRIMARY KEY, signKey TEXT NOT NULL) WITHOUT ROWID;
      CREATE TABLE used_challenge (value TEXT PRIMARY KEY, expires INTEGER NOT NULL) WITHOUT ROWID;
      CREATE TABLE session (
        number INTEGER PRIMARY KEY AUTOINCREMENT,
        hash TEXT NOT NULL UNIQUE,
        device TEXT NOT NULL,
        expires INTEGER NOT NULL
      );
    `);
  }

  /** Null when nobody has created the group. Asking about it stores nothing: a stored object costs money. */
  info(): GroupInfo | null {
    const hasTable = this.sql.exec("SELECT 1 FROM sqlite_master WHERE name = 'info'").toArray().length > 0;
    return hasTable ? (this.sql.exec<GroupInfo>("SELECT * FROM info").toArray()[0] ?? null) : null;
  }

  signKey(device: string): string | null {
    const rows = this.sql.exec<{ signKey: string }>("SELECT signKey FROM member WHERE device = ?", device).toArray();
    return rows[0]?.signKey ?? null;
  }

  /** Stores the roster and returns devices whose earlier access has ended: removed ones and those with a new key. */
  replace(roster: Roster, documentHash: string, now: number, challengeKey: ArrayBuffer): string[] {
    const ended = this.sql
      .exec<{ device: string; signKey: string }>("SELECT device, signKey FROM member")
      .toArray()
      .filter(({ device, signKey }) => roster.members.get(device) !== signKey)
      .map(({ device }) => device);
    for (const device of ended) this.remove(device);
    this.sql.exec(
      "INSERT OR REPLACE INTO info VALUES (1, ?, ?, ?, ?, ?, ?, ?)",
      roster.route,
      roster.group,
      roster.owner,
      roster.epoch,
      documentHash,
      now,
      challengeKey,
    );
    for (const [device, signKey] of roster.members) {
      this.sql.exec("INSERT OR IGNORE INTO member VALUES (?, ?)", device, signKey);
    }
    return ended;
  }

  remove(device: string): void {
    this.sql.exec("DELETE FROM member WHERE device = ?", device);
    this.sql.exec("DELETE FROM session WHERE device = ?", device);
  }

  /** True once for each challenge. It is remembered as long as it could be used again. */
  useChallenge(value: string, expires: number, now: number): boolean {
    this.sql.exec("DELETE FROM used_challenge WHERE expires <= ?", now);
    return (
      this.sql.exec("INSERT OR IGNORE INTO used_challenge VALUES (?, ?) RETURNING 1", value, expires).toArray().length > 0
    );
  }

  addSession(hash: string, device: string, now: number): void {
    this.sql.exec("DELETE FROM session WHERE expires <= ?", now);
    this.sql.exec("INSERT INTO session (hash, device, expires) VALUES (?, ?, ?)", hash, device, now + SESSION_MS);
    this.sql.exec(
      `DELETE FROM session WHERE device = ? AND number NOT IN
        (SELECT number FROM session WHERE device = ? ORDER BY number DESC LIMIT ?)`,
      device,
      device,
      MAX_SESSIONS_PER_DEVICE,
    );
    this.touch(now);
  }

  /** The device of a live session. Sessions of a removed device are deleted with it. */
  requireSession(hash: string, now: number): string {
    const rows = this.sql
      .exec<{ device: string }>("SELECT device FROM session WHERE hash = ? AND expires > ?", hash, now)
      .toArray();
    if (rows[0] === undefined) throw new ApiError(401, "SESSION_REQUIRED");
    return rows[0].device;
  }

  touch(now: number): void {
    this.sql.exec("UPDATE info SET lastSeen = ?", now);
  }
}
