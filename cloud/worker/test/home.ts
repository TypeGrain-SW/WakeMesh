import { env, exports } from "cloudflare:workers";
import { concat, toBase64Url, uint64, uuidBytes } from "../src/bytes";
import { signedContext } from "../src/crypto";
import { decodeKey } from "../src/roster";

export const HOST = "relay.test";
export const ENROLL_KEY = "test-enroll-key";

type Bytes = Uint8Array<ArrayBuffer>;

/** A device of the app: it signs in DER, like Java. */
export class Device {
  private constructor(
    readonly id: string,
    readonly signKey: Bytes,
    private readonly secret: CryptoKey,
  ) {}

  static async create(id: string = crypto.randomUUID()): Promise<Device> {
    const pair = (await crypto.subtle.generateKey({ name: "ECDSA", namedCurve: "P-256" }, true, [
      "sign",
      "verify",
    ])) as CryptoKeyPair;
    const spki = (await crypto.subtle.exportKey("spki", pair.publicKey)) as ArrayBuffer;
    return new Device(id, new Uint8Array(spki), pair.privateKey);
  }

  async sign(bytes: Bytes): Promise<Bytes> {
    const raw = new Uint8Array(await crypto.subtle.sign({ name: "ECDSA", hash: "SHA-256" }, this.secret, bytes));
    const body = concat(derInteger(raw.slice(0, 32)), derInteger(raw.slice(32)));
    return concat(Uint8Array.of(0x30, body.byteLength), body);
  }
}

function derInteger(digits: Bytes): Bytes {
  const significant = digits.slice(digits.findIndex((digit) => digit !== 0));
  const padded = (significant[0] ?? 0) > 0x7f ? concat(Uint8Array.of(0), significant) : significant;
  return concat(Uint8Array.of(0x02, padded.byteLength), padded);
}

export interface RosterFields {
  route: string;
  group: string;
  epoch: number;
  owner: string;
  members: Pick<Device, "id" | "signKey">[];
}

const uint16 = (value: number): Bytes => Uint8Array.of(value >> 8, value & 0xff);

export async function rosterBody(fields: RosterFields, signer: Device): Promise<Bytes> {
  const document = concat(
    uuidBytes(fields.route),
    uuidBytes(fields.group),
    uint64(fields.epoch),
    uuidBytes(fields.owner),
    Uint8Array.of(fields.members.length),
    ...fields.members.flatMap(({ id, signKey }) => [uuidBytes(id), uint16(signKey.byteLength), signKey]),
  );
  const signature = await signer.sign(signedContext("roster", document));
  return concat(document, uint16(signature.byteLength), signature);
}

export interface SendOptions {
  key?: string;
  ttl?: number | string;
  body?: Bytes;
}

/** A phone, a bedroom and an office that share one route. Requests go through the whole Worker. */
export class Home {
  readonly route = crypto.randomUUID();
  readonly group = crypto.randomUUID();
  private epoch = 1;
  private readonly tokens = new Map<string, string>();

  private constructor(
    readonly phone: Device,
    readonly bedroom: Device,
    readonly office: Device,
  ) {}

  static async create(): Promise<Home> {
    return new Home(await Device.create(), await Device.create(), await Device.create());
  }

  /** A group that exists in the cloud, with everybody signed in. */
  static async open(): Promise<Home> {
    const home = await Home.create();
    expectStatus(await home.enroll(), 201);
    for (const device of home.all) await home.signIn(device);
    return home;
  }

  get all(): Device[] {
    return [this.phone, this.bedroom, this.office];
  }

  get stub(): DurableObjectStub {
    return (env as unknown as { GROUPS: DurableObjectNamespace }).GROUPS.getByName(this.route);
  }

  fields(change: Partial<RosterFields> = {}): RosterFields {
    const current = { route: this.route, group: this.group, epoch: this.epoch, owner: this.phone.id, members: this.all };
    return { ...current, ...change };
  }

  request(method: string, path: string, init: RequestInit = {}, device?: Device): Promise<Response> {
    const headers = new Headers(init.headers);
    if (!headers.has("WakeMesh-Route")) headers.set("WakeMesh-Route", this.route);
    const token = device && this.tokens.get(device.id);
    if (token) headers.set("Authorization", `Bearer ${token}`);
    const worker = (exports as unknown as { default: Fetcher }).default;
    return worker.fetch(new Request(`https://${HOST}${path}`, { ...init, method, headers }));
  }

  async enroll(
    body?: Bytes,
    headers: Record<string, string> = { "WakeMesh-Enroll-Key": ENROLL_KEY },
  ): Promise<Response> {
    const roster = body ?? (await rosterBody(this.fields(), this.phone));
    return this.request("POST", "/v1/groups", { body: roster, headers });
  }

  /** Publishes the next epoch with these changes. */
  async publish(change: Partial<RosterFields>, signer = this.phone, by = this.phone): Promise<Response> {
    const body = await rosterBody(this.fields({ epoch: this.epoch + 1, ...change }), signer);
    const response = await this.request("PUT", "/v1/roster", { body }, by);
    if (response.ok) this.epoch++;
    return response;
  }

  challenge(device: Device): Promise<Response> {
    return this.request("POST", "/v1/challenges", { body: JSON.stringify({ device: device.id }) });
  }

  async prove(device: Device, challenge: string, signer = device, host = HOST): Promise<Response> {
    const proof = signedContext(
      "session",
      uuidBytes(this.route),
      uuidBytes(device.id),
      Uint8Array.from(decodeKey(challenge)),
      new TextEncoder().encode(host),
    );
    const signature = toBase64Url(await signer.sign(proof));
    return this.request("POST", "/v1/sessions", { body: JSON.stringify({ device: device.id, challenge, signature }) });
  }

  async signIn(device: Device): Promise<void> {
    const { challenge } = await (await this.challenge(device)).json<{ challenge: string }>();
    const response = await this.prove(device, challenge);
    expectStatus(response, 201);
    this.tokens.set(device.id, (await response.json<{ token: string }>()).token);
  }

  /** The relay cannot open a frame, so the sealed part is only text here. */
  frame(from: Device, to: Device, text: string, group = this.group): Bytes {
    const sealed = concat(new Uint8Array(48), new TextEncoder().encode(text));
    const header = [uuidBytes(group), uuidBytes(from.id), uuidBytes(to.id), uint64(this.epoch)];
    return concat(Uint8Array.of(1, 1), ...header, uint16(1), Uint8Array.of(0), sealed);
  }

  send(from: Device, to: Device, text: string, options: SendOptions = {}): Promise<Response> {
    const headers = {
      "Idempotency-Key": options.key ?? crypto.randomUUID(),
      "WakeMesh-Ttl": String(options.ttl ?? 3600),
    };
    return this.request("POST", "/v1/mailbox", { body: options.body ?? this.frame(from, to, text), headers }, from);
  }

  replay(device: Device, after = 0, resynced = 0): Promise<Response> {
    return this.request("GET", `/v1/mailbox?after=${after}&resynced=${resynced}`, {}, device);
  }

  /** Cursors and texts of one page. */
  async read(device: Device, after = 0, resynced = 0): Promise<[number, string][]> {
    const response = await this.replay(device, after, resynced);
    expectStatus(response, 200);
    return readPage(new Uint8Array(await response.arrayBuffer()));
  }

  acknowledge(device: Device, cursor: unknown): Promise<Response> {
    return this.request("POST", "/v1/receipts", { body: JSON.stringify({ cursor }) }, device);
  }

  async stream(device: Device, after = 0, resynced = 0): Promise<Stream> {
    const path = `/v1/stream?after=${after}&resynced=${resynced}`;
    return new Stream(await this.request("GET", path, { headers: { Upgrade: "websocket" } }, device));
  }
}

/** The side of the device. */
export class Stream {
  readonly received: [number, string][] = [];
  closeCode: number | null = null;
  readonly status: number;
  private readonly socket: WebSocket | null;

  constructor(response: Response) {
    this.status = response.status;
    this.socket = response.webSocket;
    if (this.socket === null) return;
    this.socket.binaryType = "arraybuffer";
    this.socket.addEventListener("message", ({ data }) => {
      const bytes = new Uint8Array(data as ArrayBuffer);
      this.received.push([Number(new DataView(bytes.buffer).getBigUint64(0)), readText(bytes.slice(8))]);
    });
    this.socket.addEventListener("close", ({ code }) => {
      this.closeCode = code;
    });
    this.socket.accept();
  }

  get texts(): string[] {
    return this.received.map(([, text]) => text);
  }

  acknowledge(cursor: number): void {
    this.sendRaw(uint64(cursor));
  }

  sendRaw(message: string | Bytes): void {
    this.socket?.send(message);
  }
}

const readText = (frame: Bytes): string => new TextDecoder().decode(frame.slice(58 + 2 + 1 + 48));

function readPage(bytes: Bytes): [number, string][] {
  const view = new DataView(bytes.buffer);
  const frames: [number, string][] = [];
  for (let offset = 0; offset < bytes.byteLength; ) {
    const start = offset + 12;
    const end = start + view.getUint32(offset + 8);
    frames.push([Number(view.getBigUint64(offset)), readText(bytes.slice(start, end))]);
    offset = end;
  }
  return frames;
}

function expectStatus(response: Response, status: number): void {
  if (response.status !== status) throw new Error(`expected ${status}, got ${response.status}`);
}
