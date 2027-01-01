import { evictDurableObject, runDurableObjectAlarm, runInDurableObject } from "cloudflare:test";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { MAX_BODY_BYTES, MAX_QUEUED_FRAMES, MAX_TTL_SECONDS, PAGE_FRAMES } from "../src/limits";
import { Home } from "./home";

const START = Date.parse("2027-01-04T06:00:00Z");
const HOUR_MS = 3600 * 1000;

/** Storage and stream events of the other side are delivered in the next turns of the event loop. */
const eventually = (check: () => void) => vi.waitFor(check, { timeout: 2000, interval: 5 });

let home: Home;

beforeEach(async () => {
  vi.useFakeTimers({ toFake: ["Date"], now: START });
  home = await Home.open();
});

afterEach(() => {
  vi.useRealTimers();
});

const advance = (ms: number) => vi.setSystemTime(Date.now() + ms);

async function errorOf(response: Response): Promise<Record<string, unknown>> {
  return { status: response.status, ...(await response.json<Record<string, unknown>>()) };
}

const numbers = (count: number, from = 1) => Array.from({ length: count }, (_, index) => String(index + from));

describe("queue", () => {
  it("keeps the order and the recipient, and repeats frames until the receipt", async () => {
    expect((await home.send(home.phone, home.bedroom, "plan 1")).status).toBe(202);
    await home.send(home.phone, home.office, "for the office");
    await home.send(home.office, home.bedroom, "stop");

    const expected = [
      [1, "plan 1"],
      [2, "stop"],
    ];
    expect(await home.read(home.bedroom)).toEqual(expected);
    expect(await home.read(home.bedroom)).toEqual(expected);
    expect(await home.read(home.office)).toEqual([[1, "for the office"]]);

    expect((await home.acknowledge(home.bedroom, 1)).status).toBe(204);
    expect(await home.read(home.bedroom, 1)).toEqual([[2, "stop"]]);
  });

  it("survives the unloading of the object", async () => {
    await home.send(home.phone, home.bedroom, "plan");
    await evictDurableObject(home.stub);
    expect(await home.read(home.bedroom)).toEqual([[1, "plan"]]);
  });

  it("accepts a repeated request once, also after the receipt", async () => {
    const key = crypto.randomUUID();
    await home.send(home.phone, home.bedroom, "plan", { key });
    expect((await home.send(home.phone, home.bedroom, "plan", { key })).status).toBe(202);
    expect(await home.read(home.bedroom)).toEqual([[1, "plan"]]);

    await home.acknowledge(home.bedroom, 1);
    await home.send(home.phone, home.bedroom, "plan", { key });
    expect(await home.read(home.bedroom, 1)).toEqual([]);
  });

  it("refuses the same key for another frame", async () => {
    const key = crypto.randomUUID();
    await home.send(home.phone, home.bedroom, "plan 1", { key });
    const response = await home.send(home.phone, home.bedroom, "plan 2", { key });
    expect(await errorOf(response)).toEqual({ status: 409, error: "KEY_REUSED" });
  });

  it("gives a long queue in pages", async () => {
    for (const text of numbers(PAGE_FRAMES + 1)) await home.send(home.phone, home.bedroom, text);
    const first = await home.replay(home.bedroom);
    expect(first.headers.get("WakeMesh-More")).toBe("1");
    expect(await home.read(home.bedroom)).toHaveLength(PAGE_FRAMES);
    const second = await home.replay(home.bedroom, PAGE_FRAMES);
    expect(second.headers.get("WakeMesh-More")).toBe("0");
    expect(await home.read(home.bedroom, PAGE_FRAMES)).toEqual([[PAGE_FRAMES + 1, String(PAGE_FRAMES + 1)]]);
  });

  it("refuses a receipt for a frame the device was never given", async () => {
    await home.send(home.phone, home.bedroom, "plan");
    expect(await errorOf(await home.acknowledge(home.bedroom, 1))).toEqual({ status: 409, error: "UNKNOWN_CURSOR" });
    expect(await home.read(home.bedroom)).toEqual([[1, "plan"]]);
    for (const cursor of [-1, 1.5, "1", null, 2 ** 60]) {
      expect((await home.acknowledge(home.bedroom, cursor)).status).toBe(400);
    }
  });
});

/** T16: a device that was away longer than the frames live compares its state instead of playing old messages. */
describe("loss", () => {
  it("never gives an expired frame and asks for a resync once", async () => {
    await home.send(home.phone, home.bedroom, "long", { ttl: 7200 });
    await home.send(home.phone, home.bedroom, "short", { ttl: 60 });
    await home.send(home.phone, home.bedroom, "last", { ttl: 7200 });
    advance(60_000);

    const answer = await errorOf(await home.replay(home.bedroom));
    expect(answer).toEqual({ status: 410, error: "RESYNC_REQUIRED", lost: 2, resumeAfter: 0 });
    expect(await home.read(home.bedroom, 0, 2)).toEqual([
      [1, "long"],
      [3, "last"],
    ]);
    await home.acknowledge(home.bedroom, 3);
    expect(await home.read(home.bedroom, 3)).toEqual([]);
  });

  it("asks for a resync when everything has expired, and then continues", async () => {
    await home.send(home.phone, home.bedroom, "plan", { ttl: 60 });
    advance(61_000);
    await home.signIn(home.bedroom);
    const answer = await errorOf(await home.replay(home.bedroom));
    expect(answer).toMatchObject({ status: 410, lost: 1, resumeAfter: 1 });
    await home.send(home.phone, home.bedroom, "new plan");
    expect(await home.read(home.bedroom, 1, 1)).toEqual([[2, "new plan"]]);
  });

  it("remembers the newest loss when an older frame expires later", async () => {
    await home.send(home.phone, home.bedroom, "long", { ttl: 120 });
    await home.send(home.phone, home.bedroom, "short", { ttl: 60 });
    for (const text of ["3", "4"]) {
      advance(60_000);
      await home.send(home.phone, home.bedroom, text);
    }
    expect(await errorOf(await home.replay(home.bedroom, 1))).toMatchObject({ status: 410, lost: 2, resumeAfter: 2 });
  });

  it("does not count a frame as lost when the device has stored it", async () => {
    await home.send(home.phone, home.bedroom, "plan", { ttl: 60 });
    await home.read(home.bedroom);
    advance(60_000);
    expect(await home.read(home.bedroom, 1)).toEqual([]);
  });

  it("drops the oldest frames of a full queue and tells the recipient", async () => {
    await home.send(home.office, home.bedroom, "from the office");
    for (const text of numbers(MAX_QUEUED_FRAMES + 2)) {
      if (Number(text) % 100 === 0) advance(60_000);
      await home.send(home.phone, home.bedroom, text);
    }
    const answer = await errorOf(await home.replay(home.bedroom));
    expect(answer).toMatchObject({ status: 410, lost: 3, resumeAfter: 0 });
    const page = await home.read(home.bedroom, 0, 3);
    expect(page.slice(0, 2)).toEqual([
      [1, "from the office"],
      [4, "3"],
    ]);
  });

  it("limits the queue also by its size", async () => {
    const big = "x".repeat(60_000);
    for (const text of numbers(36)) await home.send(home.phone, home.bedroom, text + big);
    const answer = await errorOf(await home.replay(home.bedroom));
    expect(answer).toMatchObject({ status: 410, lost: 2, resumeAfter: 2 });
  });

  it.each([5, 0])("does not trust a cursor the relay does not have any more: %i", async (after) => {
    await home.send(home.phone, home.bedroom, "1");
    await home.read(home.bedroom);
    await home.acknowledge(home.bedroom, 1);
    await home.send(home.phone, home.bedroom, "2");
    const answer = await errorOf(await home.replay(home.bedroom, after));
    expect(answer).toMatchObject({ status: 410, lost: 1, resumeAfter: 1 });
  });

  it("removes expired frames from the storage without a request", async () => {
    await home.send(home.phone, home.bedroom, "plan", { ttl: 60 });
    const count = () =>
      runInDurableObject(home.stub, (_, { storage }) =>
        storage.sql.exec("SELECT (SELECT COUNT(*) FROM frame) + (SELECT COUNT(*) FROM accepted) AS n").one(),
      );
    expect(await count()).toEqual({ n: 2 });
    advance(60_000);
    expect(await runDurableObjectAlarm(home.stub)).toBe(true);
    expect(await count()).toEqual({ n: 0 });
  });
});

describe("request", () => {
  it.each([0, MAX_TTL_SECONDS + 1, "-1", "1e3", ""])("refuses the lifetime %s", async (ttl) => {
    expect((await home.send(home.phone, home.bedroom, "plan", { ttl })).status).toBe(400);
  });

  it("accepts the largest frame of the app and refuses a larger one", async () => {
    const empty = home.frame(home.phone, home.bedroom, "").byteLength;
    const largest = "x".repeat(MAX_BODY_BYTES - empty);
    expect((await home.send(home.phone, home.bedroom, largest)).status).toBe(202);
    expect((await home.send(home.phone, home.bedroom, `${largest}x`)).status).toBe(413);
  });

  it("refuses a frame it cannot read", async () => {
    const frame = home.frame(home.phone, home.bedroom, "plan");
    const other = frame.slice();
    other[0] = 2;
    expect(await errorOf(await home.send(home.phone, home.bedroom, "", { body: other }))).toMatchObject({
      status: 400,
      error: "UNSUPPORTED_VERSION",
    });
    const short = await home.send(home.phone, home.bedroom, "", { body: frame.slice(0, 100) });
    expect(await errorOf(short)).toMatchObject({ status: 400, error: "BAD_FRAME" });
  });

  it("refuses a frame in the name of another device, for a stranger and for another group", async () => {
    const frames = [
      home.frame(home.phone, home.bedroom, "forged"),
      home.frame(home.office, (await Home.create()).bedroom, "stranger"),
      home.frame(home.office, home.bedroom, "group", crypto.randomUUID()),
      home.frame(home.office, home.office, "itself"),
    ];
    for (const body of frames) {
      expect((await home.send(home.office, home.bedroom, "", { body })).status).toBe(403);
    }
    expect(await home.read(home.bedroom)).toEqual([]);
  });
});

describe("stream", () => {
  it("gives what waited and what comes, and stops repeating after the receipt", async () => {
    await home.send(home.phone, home.bedroom, "waited");
    const stream = await home.stream(home.bedroom);
    await home.send(home.phone, home.bedroom, "came");
    await eventually(() => expect(stream.texts).toEqual(["waited", "came"]));

    stream.acknowledge(1);
    await eventually(async () => expect((await home.replay(home.bedroom)).status).toBe(410));
    expect(await home.read(home.bedroom, 1)).toEqual([[2, "came"]]);
  });

  it("continues after the object was unloaded", async () => {
    const stream = await home.stream(home.bedroom);
    await home.send(home.phone, home.bedroom, "1");
    await evictDurableObject(home.stub);
    await home.send(home.phone, home.bedroom, "2");
    await eventually(() => expect(stream.texts).toEqual(["1", "2"]));
  });

  it("waits for receipts when the device does not keep up", async () => {
    const stream = await home.stream(home.bedroom);
    for (const text of numbers(PAGE_FRAMES + 3)) await home.send(home.phone, home.bedroom, text);
    await eventually(() => expect(stream.texts).toEqual(numbers(PAGE_FRAMES)));
    stream.acknowledge(2);
    await eventually(() => expect(stream.texts).toEqual(numbers(PAGE_FRAMES + 2)));
    stream.acknowledge(PAGE_FRAMES);
    await eventually(() => expect(stream.texts).toEqual(numbers(PAGE_FRAMES + 3)));
  });

  it("continues after frames that the device took and confirmed over HTTP", async () => {
    const stream = await home.stream(home.bedroom);
    for (const text of numbers(PAGE_FRAMES + 2)) await home.send(home.phone, home.bedroom, text);
    await eventually(() => expect(stream.texts).toHaveLength(PAGE_FRAMES));
    await home.read(home.bedroom, PAGE_FRAMES);
    await home.acknowledge(home.bedroom, PAGE_FRAMES + 2);
    await home.send(home.phone, home.bedroom, "next");
    await eventually(() => expect(stream.texts).toEqual([...numbers(PAGE_FRAMES), "next"]));
    expect(stream.closeCode).toBeNull();
  });

  it("refuses to hide a gap when it opens and while it is open", async () => {
    await home.send(home.phone, home.bedroom, "1", { ttl: 60 });
    advance(60_000);
    expect((await home.stream(home.bedroom)).status).toBe(410);

    const stream = await home.stream(home.bedroom, 1, 1);
    for (const text of numbers(PAGE_FRAMES + 1)) await home.send(home.phone, home.bedroom, text, { ttl: 60 });
    await eventually(() => expect(stream.texts).toHaveLength(PAGE_FRAMES));
    advance(60_000);
    await home.send(home.phone, home.bedroom, "after the gap");
    await eventually(() => expect(stream.closeCode).toBe(4410));
    expect(stream.texts).toHaveLength(PAGE_FRAMES);
  });

  it("has one connection per device", async () => {
    const first = await home.stream(home.bedroom);
    const second = await home.stream(home.bedroom);
    await home.send(home.phone, home.bedroom, "plan");
    await eventually(() => expect(second.texts).toEqual(["plan"]));
    expect(first.closeCode).toBe(4000);
    expect(first.texts).toEqual([]);
  });

  it.each(["text", new Uint8Array(7), new Uint8Array(8).fill(255), Uint8Array.of(0, 0, 0, 0, 0, 0, 0, 9)])(
    "closes after a wrong receipt: %s",
    async (message) => {
      const stream = await home.stream(home.bedroom);
      stream.sendRaw(message);
      await eventually(() => expect(stream.closeCode).toBe(4400));
    },
  );

  it("needs an upgrade", async () => {
    expect((await home.request("GET", "/v1/stream?after=0", {}, home.bedroom)).status).toBe(426);
  });

  it("keeps working after the session of the device has ended", async () => {
    const stream = await home.stream(home.bedroom);
    advance(2 * HOUR_MS);
    await home.signIn(home.phone);
    await home.send(home.phone, home.bedroom, "plan");
    await eventually(() => expect(stream.texts).toEqual(["plan"]));
  });
});
