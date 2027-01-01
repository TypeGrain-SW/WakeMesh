import { ApiError } from "./http";
import { CHALLENGE_MS, MAX_SESSIONS_PER_DEVICE, SESSION_MS } from "./limits";
import type { Roster } from "./roster";

export interface GroupInfo extends Record<string, SqlStorageValue> {
  route: string;
  groupId: string;
  owner: string;
  epoch: number;
  documentHash: string;
  lastSeen: number;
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
        lastSeen INTEGER NOT NULL
      );
      CREATE TABLE member (device TEXT PRIMARY KEY, signKey TEXT NOT NULL) WITHOUT ROWID;
      CREATE TABLE challenge (value TEXT PRIMARY KEY, device TEXT NOT NULL, expires INTEGER NOT NULL) WITHOUT ROWID;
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
  replace(roster: Roster, documentHash: string, now: number): string[] {
    const ended = this.sql
      .exec<{ device: string; signKey: string }>("SELECT device, signKey FROM member")
      .toArray()
      .filter(({ device, signKey }) => roster.members.get(device) !== signKey)
      .map(({ device }) => device);
    for (const device of ended) this.remove(device);
    this.sql.exec(
      "INSERT OR REPLACE INTO info VALUES (1, ?, ?, ?, ?, ?, ?)",
      roster.route,
      roster.group,
      roster.owner,
      roster.epoch,
      documentHash,
      now,
    );
    for (const [device, signKey] of roster.members) {
      this.sql.exec("INSERT OR IGNORE INTO member VALUES (?, ?)", device, signKey);
    }
    return ended;
  }

  remove(device: string): void {
    for (const table of ["member", "session", "challenge"]) {
      this.sql.exec(`DELETE FROM ${table} WHERE device = ?`, device);
    }
  }

  /** One challenge waits at a time: asking again and again does not fill the storage. */
  addChallenge(value: string, device: string, now: number): void {
    this.sql.exec("DELETE FROM challenge WHERE device = ?", device);
    this.sql.exec("INSERT INTO challenge VALUES (?, ?, ?)", value, device, now + CHALLENGE_MS);
  }

  /** True once for each challenge. */
  useChallenge(value: string, device: string, now: number): boolean {
    return (
      this.sql
        .exec("DELETE FROM challenge WHERE value = ? AND device = ? AND expires > ? RETURNING 1", value, device, now)
        .toArray().length > 0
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
