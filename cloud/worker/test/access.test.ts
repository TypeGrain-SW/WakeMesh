import { runDurableObjectAlarm, runInDurableObject } from "cloudflare:test";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { CHALLENGE_MS, IDLE_MS, MAX_LOGINS_PER_WINDOW, MAX_REQUESTS_PER_WINDOW, MAX_SESSIONS_PER_DEVICE, SESSION_MS } from "../src/limits";
import { networkOf } from "../src/rate";
import { Device, Home, rosterBody } from "./home";

const START = Date.parse("2027-01-04T06:00:00Z");
const eventually = (check: () => void) => vi.waitFor(check, { timeout: 2000, interval: 5 });
const advance = (ms: number) => vi.setSystemTime(Date.now() + ms);

beforeEach(() => {
  vi.useFakeTimers({ toFake: ["Date"], now: START });
});

afterEach(() => {
  vi.restoreAllMocks();
  vi.useRealTimers();
});

const tables = (home: Home) =>
  runInDurableObject(
    home.stub,
    (_, { storage }) =>
      storage.sql.exec("SELECT COUNT(*) AS n FROM sqlite_master WHERE name NOT LIKE '\\_cf%' ESCAPE '\\'").one().n,
  );

const rows = (home: Home, table: string) =>
  runInDurableObject(home.stub, (_, { storage }) => storage.sql.exec(`SELECT COUNT(*) AS n FROM ${table}`).one().n);

/** Changes the storage at the moment when a handler waits for the cryptography, as another request could. */
async function duringSignatureCheck(home: Home, query: string, value: string): Promise<void> {
  const verify = crypto.subtle.verify.bind(crypto.subtle);
  await runInDurableObject(home.stub, (_, { storage }) => {
    vi.spyOn(crypto.subtle, "verify").mockImplementation(async (algorithm, ...rest) => {
      const isValid = await verify(algorithm, ...rest);
      if (algorithm !== "HMAC") storage.sql.exec(query, value);
      return isValid;
    });
  });
}

async function challengeOf(home: Home, device: Device): Promise<string> {
  return (await (await home.challenge(device)).json<{ challenge: string }>()).challenge;
}

describe("creating a group", () => {
  it("needs the enroll key and stores nothing without it", async () => {
    const home = await Home.create();
    expect((await home.enroll(undefined, {})).status).toBe(403);
    expect((await home.enroll(undefined, { "WakeMesh-Enroll-Key": "wrong" })).status).toBe(403);
    expect((await home.challenge(home.phone)).status).toBe(404);
    expect(await tables(home)).toBe(0);
  });

  it("can be repeated when the answer was lost, but not for another group", async () => {
    const home = await Home.create();
    const body = await rosterBody(home.fields(), home.phone);
    expect((await home.enroll(body)).status).toBe(201);
    expect((await home.enroll(body)).status).toBe(200);
    const thief = await Device.create();
    const taken = await rosterBody(home.fields({ owner: thief.id, members: [thief] }), thief);
    expect((await home.enroll(taken)).status).toBe(409);
  });

  it("needs the signature of the owner over its own route", async () => {
    const home = await Home.create();
    expect((await home.enroll(await rosterBody(home.fields(), home.bedroom))).status).toBe(403);
    const other = await rosterBody(home.fields({ route: crypto.randomUUID() }), home.phone);
    expect((await home.enroll(other)).status).toBe(403);
  });

  it("refuses a broken roster", async () => {
    const home = await Home.create();
    const good = await rosterBody(home.fields(), home.phone);
    const changed = good.slice();
    changed[40] = (changed[40] ?? 0) ^ 1;
    const badKey = { id: home.bedroom.id, signKey: new Uint8Array(91) };
    const broken = [
      good.slice(0, -1),
      new Uint8Array([...good, 0]),
      new Uint8Array(),
      changed,
      await rosterBody(home.fields({ epoch: 0 }), home.phone),
      await rosterBody(home.fields({ members: [home.bedroom] }), home.phone),
      await rosterBody(home.fields({ members: [home.phone, home.phone] }), home.phone),
      await rosterBody(home.fields({ members: [home.phone, badKey] }), home.phone),
      await rosterBody(home.fields({ members: Array(17).fill(home.phone) }), home.phone),
    ];
    for (const body of broken) {
      advance(60_000);
      expect([400, 403]).toContain((await home.enroll(body)).status);
    }
    expect(await tables(home)).toBe(0);
  });
});

describe("session", () => {
  it("is given once for a challenge signed by the device for this server", async () => {
    const home = await Home.open();
    const wrong = [
      async (challenge: string) => home.prove(home.bedroom, challenge, home.office),
      async (challenge: string) => home.prove(home.bedroom, challenge, home.bedroom, "other.test"),
      async (challenge: string) => home.prove(home.office, challenge),
    ];
    for (const attempt of wrong) {
      const response = await attempt(await challengeOf(home, home.bedroom));
      expect(response.status).toBe(403);
    }
    const challenge = await challengeOf(home, home.bedroom);
    expect((await home.prove(home.bedroom, challenge)).status).toBe(201);
    expect((await home.prove(home.bedroom, challenge)).status).toBe(403);
  });

  it("is not given for an old challenge", async () => {
    const home = await Home.open();
    const challenge = await challengeOf(home, home.bedroom);
    advance(CHALLENGE_MS);
    expect((await home.prove(home.bedroom, challenge)).status).toBe(403);
  });

  it("does not depend on challenges that others ask for", async () => {
    const home = await Home.open();
    const challenge = await challengeOf(home, home.bedroom);
    await home.challenge(home.bedroom);
    expect((await home.prove(home.bedroom, challenge)).status).toBe(201);
    expect(await rows(home, "used_challenge")).toBe(4);
    advance(CHALLENGE_MS);
    await home.signIn(home.bedroom);
    expect(await rows(home, "used_challenge")).toBe(1);
  });

  it("is not given for a changed challenge", async () => {
    const home = await Home.open();
    const challenge = await challengeOf(home, home.bedroom);
    const changed = (challenge.startsWith("A") ? "B" : "A") + challenge.slice(1);
    expect((await home.prove(home.bedroom, changed)).status).toBe(403);
    expect((await home.prove(home.bedroom, challenge.slice(0, 40))).status).toBe(403);
  });

  it("is kept for the last four sign-ins of a device", async () => {
    const home = await Home.open();
    const tokens: string[] = [];
    for (let index = 0; index < MAX_SESSIONS_PER_DEVICE + 1; index++) {
      const response = await home.prove(home.bedroom, await challengeOf(home, home.bedroom));
      tokens.push((await response.json<{ token: string }>()).token);
      advance(60_000);
    }
    const statuses = tokens.map(async (token) => {
      const headers = { Authorization: `Bearer ${token}` };
      return (await home.request("GET", "/v1/mailbox?after=0", { headers })).status;
    });
    expect(await Promise.all(statuses)).toEqual([401, 200, 200, 200, 200]);
    advance(SESSION_MS);
    await home.signIn(home.phone);
    expect(await rows(home, "session")).toBe(1);
  });

  it("is not given to a stranger", async () => {
    const home = await Home.open();
    expect((await home.challenge(await Device.create())).status).toBe(403);
  });

  it("ends after an hour, and a new one opens the same queue", async () => {
    const home = await Home.open();
    await home.send(home.phone, home.bedroom, "plan", { ttl: 7200 });
    advance(SESSION_MS);
    expect((await home.replay(home.bedroom)).status).toBe(401);
    await home.signIn(home.bedroom);
    expect(await home.read(home.bedroom)).toEqual([[1, "plan"]]);
  });

  it("is needed everywhere, and the token itself is not stored", async () => {
    const home = await Home.open();
    const requests: [string, string][] = [
      ["DELETE", "/v1/groups"],
      ["PUT", "/v1/roster"],
      ["POST", "/v1/mailbox"],
      ["GET", "/v1/mailbox?after=0"],
      ["POST", "/v1/receipts"],
      ["GET", "/v1/stream?after=0"],
      ["DELETE", `/v1/devices/${home.office.id}`],
    ];
    for (const [method, path] of requests) {
      expect((await home.request(method, path)).status).toBe(401);
      const headers = { Authorization: `Bearer ${"A".repeat(43)}` };
      expect((await home.request(method, path, { headers })).status).toBe(401);
    }
    const challenge = await challengeOf(home, home.bedroom);
    const { token } = await (await home.prove(home.bedroom, challenge)).json<{ token: string }>();
    const stored = await runInDurableObject(home.stub, (_, { storage }) =>
      storage.sql.exec<{ hash: string }>("SELECT hash FROM session").toArray(),
    );
    expect(stored.length).toBeGreaterThan(0);
    expect(stored.map(({ hash }) => hash)).not.toContain(token);
  });

  it("does not open another group", async () => {
    const [home, neighbour] = [await Home.open(), await Home.open()];
    const headers = { "WakeMesh-Route": neighbour.route };
    expect((await home.request("GET", "/v1/mailbox?after=0", { headers }, home.bedroom)).status).toBe(401);
  });
});

describe("revocation", () => {
  it("ends the access at once and drops what was sent by and to the device", async () => {
    const home = await Home.open();
    const stream = await home.stream(home.office);
    await home.send(home.phone, home.bedroom, "from the phone");
    await home.send(home.office, home.bedroom, "from the office");
    await home.send(home.phone, home.office, "secret plan");
    await eventually(() => expect(stream.texts).toEqual(["secret plan"]));

    const removal = await home.request("DELETE", `/v1/devices/${home.office.id}`, {}, home.phone);
    expect(removal.status).toBe(204);
    await eventually(() => expect(stream.closeCode).toBe(4403));
    expect((await home.replay(home.office)).status).toBe(401);
    expect((await home.challenge(home.office)).status).toBe(403);
    expect((await home.send(home.phone, home.office, "more")).status).toBe(403);

    expect(await home.replay(home.bedroom).then(({ status }) => status)).toBe(410);
    expect(await home.read(home.bedroom, 0, 1)).toEqual([[1, "from the phone"]]);
    expect(await rows(home, "accepted")).toBe(1);
  });

  it("is only for the owner, and not for the owner itself", async () => {
    const home = await Home.open();
    const remove = (device: Device, by: Device) => home.request("DELETE", `/v1/devices/${device.id}`, {}, by);
    expect((await remove(home.office, home.bedroom)).status).toBe(403);
    expect((await remove(home.phone, home.phone)).status).toBe(409);
    expect((await home.replay(home.office)).status).toBe(200);
  });

  it("is not undone by the roster of the same epoch", async () => {
    const home = await Home.open();
    await home.request("DELETE", `/v1/devices/${home.office.id}`, {}, home.phone);
    const body = await rosterBody(home.fields(), home.phone);
    expect((await home.request("PUT", "/v1/roster", { body }, home.phone)).status).toBe(204);
    expect((await home.challenge(home.office)).status).toBe(403);
  });

  it("happens with a roster without the device", async () => {
    const home = await Home.open();
    const stream = await home.stream(home.office);
    expect((await home.publish({ members: [home.phone, home.bedroom] })).status).toBe(204);
    await eventually(() => expect(stream.closeCode).toBe(4403));
    expect((await home.replay(home.office)).status).toBe(401);
    expect((await home.replay(home.bedroom)).status).toBe(200);
  });

  it("wins over a session proof that is being checked", async () => {
    const home = await Home.open();
    const challenge = await challengeOf(home, home.office);
    await duringSignatureCheck(home, "DELETE FROM member WHERE device = ?", home.office.id);
    expect((await home.prove(home.office, challenge)).status).toBe(403);
  });

  it("does not let a returned device use its old cursor for new frames", async () => {
    const home = await Home.open();
    for (const text of ["1", "2"]) await home.send(home.phone, home.office, text);
    await home.read(home.office);
    await home.acknowledge(home.office, 1);
    await home.publish({ members: [home.phone, home.bedroom] });
    await home.publish({ members: home.all });
    await home.signIn(home.office);
    await home.send(home.phone, home.office, "3");
    expect((await home.replay(home.office, 1)).status).toBe(410);
    expect(await home.read(home.office, 2)).toEqual([[3, "3"]]);
  });
});

describe("deleting the group", () => {
  const remove = (home: Home, by: Device) => home.request("DELETE", "/v1/groups", {}, by);

  it("leaves nothing and ends every connection", async () => {
    const home = await Home.open();
    await home.send(home.phone, home.office, "plan");
    const streams = [await home.stream(home.bedroom), await home.stream(home.phone)];
    expect((await remove(home, home.phone)).status).toBe(204);
    await eventually(() => expect(streams.map(({ closeCode }) => closeCode)).toEqual([4403, 4403]));
    expect(await tables(home)).toBe(0);
    expect(await runInDurableObject(home.stub, (_, { storage }) => storage.getAlarm())).toBeNull();
    expect((await home.replay(home.office)).status).toBe(404);
    expect((await home.challenge(home.phone)).status).toBe(404);
  });

  it("is over also when it is asked for again", async () => {
    const home = await Home.open();
    await remove(home, home.phone);
    expect((await remove(home, home.phone)).status).toBe(404);
  });

  it("is only for the owner", async () => {
    const home = await Home.open();
    await home.send(home.phone, home.office, "plan");
    expect((await remove(home, home.bedroom)).status).toBe(403);
    expect(await home.read(home.office)).toEqual([[1, "plan"]]);
  });

  it("does not open a group that is started at the same address to the old sessions", async () => {
    const home = await Home.open();
    await home.send(home.phone, home.office, "old plan");
    await remove(home, home.phone);
    expect((await home.enroll()).status).toBe(201);
    expect((await home.replay(home.office)).status).toBe(401);
    await home.signIn(home.office);
    expect(await home.read(home.office)).toEqual([]);
  });
});

describe("roster", () => {
  it("must be newer and signed by the owner of this group", async () => {
    const home = await Home.open();
    const members = [home.phone, home.bedroom];
    expect((await home.publish({ members }, home.bedroom)).status).toBe(403);
    expect((await home.publish({ members }, home.phone, home.bedroom)).status).toBe(403);
    expect((await home.publish({ members, epoch: 1 })).status).toBe(409);
    expect((await home.publish({ group: crypto.randomUUID() })).status).toBe(403);
    expect((await home.publish({ route: crypto.randomUUID() })).status).toBe(403);
    expect((await home.publish({ owner: home.bedroom.id })).status).toBe(403);
    expect((await home.replay(home.office)).status).toBe(200);
  });

  it("is refused when the key of the owner changes while the signature is being checked", async () => {
    const home = await Home.open();
    await duringSignatureCheck(home, "UPDATE member SET signKey = 'new' WHERE device = ?", home.phone.id);
    expect((await home.publish({ members: [home.phone] })).status).toBe(409);
  });

  /** ADR-007: the earlier key signs the roster with the new one. */
  it("changes the key of the owner when the earlier key signed it", async () => {
    const home = await Home.open();
    await home.send(home.bedroom, home.phone, "before");
    const renewed = await Device.create(home.phone.id);
    const members = [renewed, home.bedroom, home.office];
    expect((await home.publish({ members }, renewed)).status).toBe(403);
    expect((await home.publish({ members })).status).toBe(204);

    expect((await home.replay(home.phone)).status).toBe(401);
    const challenge = await challengeOf(home, home.phone);
    expect((await home.prove(home.phone, challenge)).status).toBe(403);
    await home.signIn(renewed);
    expect((await home.publish({ members: [renewed, home.bedroom] }, home.phone, renewed)).status).toBe(403);
    expect((await home.publish({ members: [renewed, home.bedroom] }, renewed, renewed)).status).toBe(204);
  });
});

describe("limits", () => {
  it("slows down sign-in attempts and says when to come back", async () => {
    const home = await Home.open();
    advance(60_000);
    for (let index = 0; index < MAX_LOGINS_PER_WINDOW; index++) await home.challenge(home.bedroom);
    const response = await home.challenge(home.bedroom);
    expect(response.status).toBe(429);
    expect(response.headers.get("Retry-After")).toBe("60");
    advance(60_000);
    expect((await home.challenge(home.bedroom)).status).toBe(200);
  });

  it("lets the members in when a crowd of strangers asks", async () => {
    const home = await Home.open();
    advance(60_000);
    for (let start = 0; start < 1100; start += 100) {
      const crowd = Array.from({ length: 100 }, (_, index) => `10.0.${start / 100}.${index}`).map((address) =>
        home.request("POST", "/v1/challenges", { body: "x", headers: { "CF-Connecting-IP": address } }),
      );
      await Promise.all(crowd);
    }
    expect((await home.challenge(home.phone)).status).toBe(200);
    expect((await home.send(home.bedroom, home.phone, "stop")).status).toBe(202);
  });

  it("counts an IPv6 network as one address", () => {
    expect(networkOf("2001:db8:1:2:3:4:5:6")).toBe("2001:db8:1:2");
    expect(networkOf("2001:0DB8:0001:2::6")).toBe("2001:db8:1:2");
    expect(networkOf("2001:db8::6")).toBe("2001:db8:0:0");
    expect(networkOf("::1")).toBe("0:0:0:0");
    expect(networkOf("192.0.2.1")).toBe("192.0.2.1");
  });

  it("slows down one device and not the others", async () => {
    const home = await Home.open();
    advance(60_000);
    for (let index = 0; index < MAX_REQUESTS_PER_WINDOW; index++) await home.replay(home.office);
    expect((await home.replay(home.office)).status).toBe(429);
    expect((await home.replay(home.bedroom)).status).toBe(200);
  });
});

describe("unused group", () => {
  it("is deleted after a long time", async () => {
    const home = await Home.open();
    advance(IDLE_MS - 1);
    expect(await runDurableObjectAlarm(home.stub)).toBe(true);
    expect((await home.challenge(home.phone)).status).toBe(200);
    advance(1);
    await runDurableObjectAlarm(home.stub);
    expect((await home.challenge(home.phone)).status).toBe(404);
    expect(await tables(home)).toBe(0);
  });

  it("is kept while a device is connected", async () => {
    const home = await Home.open();
    const stream = await home.stream(home.bedroom);
    advance(IDLE_MS);
    await runDurableObjectAlarm(home.stub);
    expect((await home.challenge(home.phone)).status).toBe(200);
    expect(stream.closeCode).toBeNull();
  });
});

describe("address", () => {
  it("needs a route and a known path", async () => {
    const home = await Home.open();
    const headers = { "WakeMesh-Route": "home" };
    expect((await home.request("GET", "/v1/mailbox?after=0", { headers })).status).toBe(400);
    expect((await home.request("GET", "/v1/other")).status).toBe(404);
  });
});
