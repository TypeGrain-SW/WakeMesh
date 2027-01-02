import { DurableObject } from "cloudflare:workers";
import { concat, fromBase64Url, isUuid, toBase64Url, uint64, uuidBytes } from "./bytes";
import { createChallenge, readChallenge } from "./challenge";
import { sameSecret, sha256, signedContext, verifySignature } from "./crypto";
import { readFrameHeader } from "./frame";
import { ApiError, parseNumber, readBody } from "./http";
import {
  CHALLENGE_MS,
  IDLE_MS,
  MAX_LOGINS_PER_WINDOW,
  MAX_REQUESTS_PER_WINDOW,
  MAX_TTL_SECONDS,
  PAGE_FRAMES,
  SESSION_MS,
} from "./limits";
import { Mailboxes } from "./mailbox";
import { type GroupInfo, Members } from "./members";
import { RateLimiter, networkOf } from "./rate";
import { decodeKey, isSignedBy, readRoster } from "./roster";

export interface Env {
  GROUPS: DurableObjectNamespace<GroupRelay>;
  /** Without it nobody can create a group. */
  ENROLL_KEY?: string;
  /** Where groups live. It is part of their address: after a change the earlier groups are not found. */
  JURISDICTION?: DurableObjectJurisdiction;
}

/** Codes of a closed stream. The device must not read any of them as its removal from the group, see ADR-008. */
export const CLOSE = { REPLACED: 4000, BAD_RECEIPT: 4400, ACCESS_ENDED: 4403, RESYNC_REQUIRED: 4410 } as const;

/** Kept with the socket while the object sleeps. */
interface StreamState {
  device: string;
  sent: number;
  resynced: number;
}

/**
 * The relay of one group. It stores sealed frames until the recipient confirms them and knows only who may use it.
 *
 * Another request can run at every `await`. Therefore each handler first does all asynchronous work, and only then
 * checks the access and changes the storage in one synchronous step.
 */
export class GroupRelay extends DurableObject<Env> {
  private readonly members = new Members(this.ctx.storage.sql);
  private readonly mailboxes = new Mailboxes(this.ctx.storage.sql);
  /** Apart from each other: attempts of strangers must not use up what the members need. */
  private readonly logins = new RateLimiter(MAX_LOGINS_PER_WINDOW);
  private readonly requests = new RateLimiter(MAX_REQUESTS_PER_WINDOW);

  constructor(ctx: DurableObjectState, env: Env) {
    super(ctx, env);
    ctx.setWebSocketAutoResponse(new WebSocketRequestResponsePair("ping", "pong"));
  }

  override async fetch(request: Request): Promise<Response> {
    try {
      return await this.handle(request);
    } catch (error) {
      if (error instanceof ApiError) return error.toResponse();
      throw error;
    }
  }

  private async handle(request: Request): Promise<Response> {
    const url = new URL(request.url);
    const device = /^\/v1\/devices\/([^/]+)$/.exec(url.pathname)?.[1];
    if (device !== undefined && request.method === "DELETE") return this.removeDevice(request, device);
    switch (`${request.method} ${url.pathname}`) {
      case "POST /v1/groups":
        return this.createGroup(request);
      case "DELETE /v1/groups":
        return this.deleteGroup(request);
      case "PUT /v1/roster":
        return this.replaceRoster(request);
      case "POST /v1/challenges":
        return this.issueChallenge(request);
      case "POST /v1/sessions":
        return this.openSession(request, url.host);
      case "POST /v1/mailbox":
        return this.send(request);
      case "GET /v1/mailbox":
        return this.replay(request, url);
      case "POST /v1/receipts":
        return this.receive(request);
      case "GET /v1/stream":
        return this.openStream(request, url);
      default:
        throw new ApiError(404, "NOT_FOUND");
    }
  }

  private async createGroup(request: Request): Promise<Response> {
    this.limitLogins(request);
    const secret = this.env.ENROLL_KEY;
    const offered = request.headers.get("WakeMesh-Enroll-Key");
    if (!secret || offered === null || !(await sameSecret(offered, secret))) throw new ApiError(403, "FORBIDDEN");
    const signed = await readRoster(await readBody(request));
    const { roster } = signed;
    const ownerKey = roster.members.get(roster.owner);
    const isOwn = roster.route === request.headers.get("WakeMesh-Route");
    if (!isOwn || ownerKey === undefined || !(await isSignedBy(signed, ownerKey))) {
      throw new ApiError(403, "FORBIDDEN");
    }
    const hash = toBase64Url(await sha256(signed.document));
    const now = Date.now();

    const isNew = this.ctx.storage.transactionSync(() => {
      const existing = this.members.info();
      if (existing !== null) {
        // The answer to the first request was lost.
        if (existing.documentHash === hash) return false;
        throw new ApiError(409, "GROUP_EXISTS");
      }
      Members.createTables(this.ctx.storage.sql);
      Mailboxes.createTables(this.ctx.storage.sql);
      this.members.replace(roster, hash, now, crypto.getRandomValues(new Uint8Array(32)).buffer);
      for (const device of roster.members.keys()) this.mailboxes.open(device);
      return true;
    });
    await this.scheduleCleanup();
    return new Response(null, { status: isNew ? 201 : 200 });
  }

  /**
   * Everything about the group goes at once. A repetition gets 404: nobody can sign in to a group that is not there.
   * The address is free again, but only the enroll key could start a group at it.
   */
  private async deleteGroup(request: Request): Promise<Response> {
    const session = await this.readSession(request);
    this.requireOwner(session, Date.now());
    // First: a closed stream confirms nothing more, so nothing looks for the tables that are gone.
    for (const socket of this.ctx.getWebSockets()) socket.close(CLOSE.ACCESS_ENDED, "ACCESS_ENDED");
    // Also deletes the alarm.
    await this.ctx.storage.deleteAll();
    return new Response(null, { status: 204 });
  }

  /** A new composition. Like in the app, a new key of the owner is believed when the earlier one signed it. */
  private async replaceRoster(request: Request): Promise<Response> {
    const session = await this.readSession(request);
    const signed = await readRoster(await readBody(request));
    const { roster } = signed;
    const ownerKey = this.ownerKey();
    if (!(await isSignedBy(signed, ownerKey))) throw new ApiError(403, "FORBIDDEN");
    const hash = toBase64Url(await sha256(signed.document));
    const now = Date.now();

    const ended = this.ctx.storage.transactionSync(() => {
      const info = this.requireOwner(session, now);
      // The key that checked the signature could change while it was being checked.
      if (this.ownerKey() !== ownerKey) throw new ApiError(409, "STALE_ROSTER", { epoch: info.epoch });
      if (info.documentHash === hash) return [];
      const isSameGroup = roster.route === info.route && roster.group === info.groupId && roster.owner === info.owner;
      if (!isSameGroup) throw new ApiError(403, "FORBIDDEN");
      if (roster.epoch <= info.epoch) throw new ApiError(409, "STALE_ROSTER", { epoch: info.epoch });
      const changed = this.members.replace(roster, hash, now, info.challengeKey);
      for (const device of changed) this.mailboxes.dropDevice(device);
      for (const device of roster.members.keys()) this.mailboxes.open(device);
      return changed;
    });
    for (const device of ended) this.closeStreams(device, CLOSE.ACCESS_ENDED, "ACCESS_ENDED");
    return new Response(null, { status: 204 });
  }

  /** Ends the access at once. Only a roster with a newer epoch can bring the device back. */
  private async removeDevice(request: Request, device: string): Promise<Response> {
    const session = await this.readSession(request);
    if (!isUuid(device)) throw new ApiError(400, "BAD_DEVICE");
    this.ctx.storage.transactionSync(() => {
      const info = this.requireOwner(session, Date.now());
      if (device === info.owner) throw new ApiError(409, "OWNER_STAYS");
      this.members.remove(device);
      this.mailboxes.dropDevice(device);
    });
    this.closeStreams(device, CLOSE.ACCESS_ENDED, "ACCESS_ENDED");
    return new Response(null, { status: 204 });
  }

  private async issueChallenge(request: Request): Promise<Response> {
    this.limitLogins(request);
    const { device } = await readJson(request);
    const { challengeKey } = this.requireGroup();
    if (!isUuid(device) || this.members.signKey(device) === null) throw new ApiError(403, "FORBIDDEN");
    const challenge = await createChallenge(challengeKey, device, Date.now());
    return Response.json({ challenge, expiresInMs: CHALLENGE_MS });
  }

  /** The signature covers the name of the server: a proof made for another server does not fit here. */
  private async openSession(request: Request, host: string): Promise<Response> {
    this.limitLogins(request);
    const body = await readJson(request);
    const device = body.device;
    const signature = fromBase64Url(body.signature);
    if (!isUuid(device) || signature === null) throw new ApiError(400, "BAD_REQUEST");
    const { route, challengeKey } = this.requireGroup();
    const signKey = this.members.signKey(device);
    const challenge = await readChallenge(challengeKey, device, body.challenge);
    if (signKey === null || challenge === null) throw new ApiError(403, "FORBIDDEN");
    const proof = signedContext(
      "session",
      uuidBytes(route),
      uuidBytes(device),
      challenge.bytes,
      new TextEncoder().encode(host),
    );
    const isProven = await verifySignature(decodeKey(signKey), signature, proof);
    const token = toBase64Url(crypto.getRandomValues(new Uint8Array(32)));
    const hash = await tokenHash(token);
    const now = Date.now();

    this.ctx.storage.transactionSync(() => {
      const isStillMember = this.members.signKey(device) === signKey;
      const isFresh = challenge.expires > now;
      if (!isProven || !isStillMember || !isFresh || !this.members.useChallenge(challenge.id, challenge.expires, now)) {
        throw new ApiError(403, "FORBIDDEN");
      }
      this.members.addSession(hash, device, now);
    });
    return Response.json({ token, expiresInMs: SESSION_MS }, { status: 201 });
  }

  /** 202 means only that the relay has the frame. The app waits for the signed answer of the recipient. */
  private async send(request: Request): Promise<Response> {
    const session = await this.readSession(request);
    const key = request.headers.get("Idempotency-Key");
    if (!isUuid(key)) throw new ApiError(400, "BAD_IDEMPOTENCY_KEY");
    const ttl = parseNumber(request.headers.get("WakeMesh-Ttl"), MAX_TTL_SECONDS);
    if (ttl === 0) throw new ApiError(400, "BAD_NUMBER");
    const frame = await readBody(request);
    const header = readFrameHeader(frame);
    const hash = toBase64Url(await sha256(frame));
    const now = Date.now();

    this.ctx.storage.transactionSync(() => {
      const { device, info } = this.requireMember(session, now);
      const isAllowed =
        header.sender === device &&
        header.group === info.groupId &&
        header.recipient !== device &&
        this.members.signKey(header.recipient) !== null;
      if (!isAllowed) throw new ApiError(403, "FORBIDDEN");
      this.mailboxes.dropExpired(now);
      this.mailboxes.put(device, header.recipient, key, hash, now + ttl * 1000, frame.buffer);
    });
    this.pump(header.recipient);
    await this.scheduleCleanup();
    return new Response(null, { status: 202 });
  }

  /** A page is `{ cursor(8) length(4) frame }*`. */
  private async replay(request: Request, url: URL): Promise<Response> {
    const session = await this.readSession(request);
    const { after, resynced } = readPosition(url);
    const device = this.enterMailbox(session);
    const newLosses = this.mailboxes.newLosses(device, after, resynced);
    if (newLosses === null) this.mailboxes.requireNoGap(device, after, resynced);
    const frames = this.mailboxes.page(device, after);
    const body = concat(
      ...frames.flatMap(({ cursor, frame }) => {
        const size = new Uint8Array(4);
        new DataView(size.buffer).setUint32(0, frame.byteLength);
        return [uint64(cursor), size, new Uint8Array(frame)];
      }),
    );
    return new Response(body, {
      headers: {
        "Content-Type": "application/octet-stream",
        "Cache-Control": "no-store",
        "WakeMesh-More": frames.length === PAGE_FRAMES ? "1" : "0",
        ...(newLosses !== null && { "WakeMesh-Losses": String(newLosses) }),
      },
    });
  }

  /**
   * The losses are stored before the answer names their number. A refusal inside the transaction would undo them, and
   * the next loss would get the same number.
   */
  private enterMailbox(session: string): string {
    return this.ctx.storage.transactionSync(() => {
      const now = Date.now();
      const member = this.requireMember(session, now);
      this.mailboxes.dropExpired(now);
      return member.device;
    });
  }

  private async receive(request: Request): Promise<Response> {
    const session = await this.readSession(request);
    const { cursor } = await readJson(request);
    if (!isCursor(cursor)) throw new ApiError(400, "BAD_NUMBER");
    const device = this.ctx.storage.transactionSync(() => {
      const member = this.requireMember(session, Date.now());
      this.mailboxes.acknowledge(member.device, cursor);
      return member.device;
    });
    this.pump(device);
    return new Response(null, { status: 204 });
  }

  private async openStream(request: Request, url: URL): Promise<Response> {
    const session = await this.readSession(request);
    if (request.headers.get("Upgrade")?.toLowerCase() !== "websocket") throw new ApiError(426, "UPGRADE_REQUIRED");
    const { after, resynced } = readPosition(url);
    const device = this.enterMailbox(session);
    this.mailboxes.requireNoGap(device, after, resynced);
    this.closeStreams(device, CLOSE.REPLACED, "REPLACED");
    const { 0: client, 1: server } = new WebSocketPair();
    this.ctx.acceptWebSocket(server, [device]);
    server.serializeAttachment({ device, sent: after, resynced } satisfies StreamState);
    this.pump(device);
    return new Response(null, { status: 101, webSocket: client });
  }

  /** The device sends only receipts: the cursor up to which it has stored everything, as 8 bytes. */
  override webSocketMessage(socket: WebSocket, message: string | ArrayBuffer): void {
    // A closed stream can still deliver what was on its way.
    if (socket.readyState !== WebSocket.OPEN) return;
    const { device } = socket.deserializeAttachment() as StreamState;
    const cursor =
      typeof message !== "string" && message.byteLength === 8 ? Number(new DataView(message).getBigUint64(0)) : null;
    try {
      if (!isCursor(cursor)) throw new ApiError(400, "BAD_NUMBER");
      this.ctx.storage.transactionSync(() => this.mailboxes.acknowledge(device, cursor));
    } catch (error) {
      if (!(error instanceof ApiError)) throw error;
      socket.close(CLOSE.BAD_RECEIPT, error.code);
      return;
    }
    this.pump(device);
  }

  /** Deletes what has expired, and the whole group when nobody has used it for a long time. */
  override async alarm(): Promise<void> {
    const info = this.members.info();
    if (info === null) return;
    const now = Date.now();
    if (this.ctx.getWebSockets().length > 0) {
      this.members.touch(now);
    } else if (now - info.lastSeen >= IDLE_MS) {
      await this.ctx.storage.deleteAll();
      return;
    }
    this.ctx.storage.transactionSync(() => this.mailboxes.dropExpired(now));
    await this.scheduleCleanup();
  }

  /** Sends what fits in the window. The rest follows the receipts, and by then it can be too old. */
  private pump(device: string): void {
    this.ctx.storage.transactionSync(() => this.mailboxes.dropExpired(Date.now()));
    for (const socket of this.ctx.getWebSockets(device)) {
      if (socket.readyState !== WebSocket.OPEN) continue;
      const state = socket.deserializeAttachment() as StreamState;
      // The device can also confirm frames that it got from a replay.
      let sent = Math.max(state.sent, this.mailboxes.acknowledged(device));
      try {
        this.mailboxes.requireNoGap(device, sent, state.resynced);
      } catch (error) {
        if (!(error instanceof ApiError)) throw error;
        socket.close(CLOSE.RESYNC_REQUIRED, error.code);
        continue;
      }
      const free = PAGE_FRAMES - this.mailboxes.countWaiting(device, sent);
      if (free <= 0) continue;
      for (const { cursor, frame } of this.mailboxes.page(device, sent, free)) {
        socket.send(concat(uint64(cursor), new Uint8Array(frame)));
        sent = cursor;
      }
      if (sent !== state.sent) socket.serializeAttachment({ ...state, sent } satisfies StreamState);
    }
  }

  private closeStreams(device: string, code: number, reason: string): void {
    for (const socket of this.ctx.getWebSockets(device)) socket.close(code, reason);
  }

  private async scheduleCleanup(): Promise<void> {
    const info = this.members.info();
    if (info === null) return;
    const idleAt = info.lastSeen + IDLE_MS;
    const at = Math.min(this.mailboxes.nextExpiry() ?? idleAt, idleAt);
    const planned = await this.ctx.storage.getAlarm();
    if (planned === null || planned > at) await this.ctx.storage.setAlarm(at);
  }

  private limitLogins(request: Request): void {
    this.logins.check(networkOf(request.headers.get("CF-Connecting-IP")), Date.now());
  }

  /** Returns the hash of the token. The handler checks the session again in its last step. */
  private async readSession(request: Request): Promise<string> {
    const token = /^Bearer ([\w-]{43})$/.exec(request.headers.get("Authorization") ?? "")?.[1];
    if (token === undefined) throw new ApiError(401, "SESSION_REQUIRED");
    const hash = await tokenHash(token);
    const now = Date.now();
    this.requests.check(this.requireMember(hash, now).device, now);
    return hash;
  }

  private requireGroup(): GroupInfo {
    const info = this.members.info();
    if (info === null) throw new ApiError(404, "NO_GROUP");
    return info;
  }

  private requireMember(session: string, now: number): { device: string; info: GroupInfo } {
    const info = this.requireGroup();
    return { device: this.members.requireSession(session, now), info };
  }

  private requireOwner(session: string, now: number): GroupInfo {
    const { device, info } = this.requireMember(session, now);
    if (device !== info.owner) throw new ApiError(403, "FORBIDDEN");
    return info;
  }

  private ownerKey(): string {
    const key = this.members.signKey(this.requireGroup().owner);
    if (key === null) throw new Error("the group has no key of its owner");
    return key;
  }
}

const tokenHash = async (token: string): Promise<string> =>
  toBase64Url(await sha256(new TextEncoder().encode(token)));

const isCursor = (value: unknown): value is number => Number.isSafeInteger(value) && (value as number) >= 0;

function readPosition(url: URL): { after: number; resynced: number } {
  return {
    after: parseNumber(url.searchParams.get("after")),
    resynced: parseNumber(url.searchParams.get("resynced") ?? "0"),
  };
}

async function readJson(request: Request): Promise<Record<string, unknown>> {
  const body = await readBody(request);
  try {
    const value: unknown = JSON.parse(new TextDecoder().decode(body));
    if (typeof value === "object" && value !== null && !Array.isArray(value)) return value as Record<string, unknown>;
  } catch {
    // Falls through to the same answer.
  }
  throw new ApiError(400, "BAD_REQUEST");
}
