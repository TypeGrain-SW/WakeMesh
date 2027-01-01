import { describe, expect, it } from "vitest";
import fixture from "../../../channel/src/test/resources/fixtures/channel/frame-v1.properties?raw";
import { concat } from "../src/bytes";
import { signedContext, verifySignature } from "../src/crypto";
import { readFrameHeader } from "../src/frame";

const values = new Map(fixture.split(/\r?\n/).map((line) => line.split("=") as [string, string]));
const textOf = (name: string): string => {
  const value = values.get(name);
  if (value === undefined) throw new Error(`the fixture has no ${name}`);
  return value;
};
const fromHex = (hex: string) => Uint8Array.from(hex.match(/../g) ?? [], (pair) => parseInt(pair, 16));

/** P-256 keys of the composition in their order: `tls` and `sign` of the phone, then of the bedroom. */
const keys = textOf("membership").match(/3059301306072a8648ce3d020106082a8648ce3d030107034200.{130}/g) ?? [];
const bedroomSignKey = fromHex(keys[3] ?? "");

/** The same fixture that the app checks: a change of the frame breaks both sides. */
describe("frame made by the app", () => {
  const frame = fromHex(textOf("frame"));
  const signatureEnd = 60 + (frame[59] ?? 0);
  const signed = concat(new TextEncoder().encode("WakeMesh/WM1/e2e\0"), frame.slice(0, 58), frame.slice(signatureEnd));
  const signature = frame.slice(60, signatureEnd);

  it("has the addresses in the open", () => {
    expect(readFrameHeader(frame)).toEqual({
      group: textOf("group"),
      sender: "20000000-0000-4000-8000-000000000002",
      recipient: textOf("recipient"),
    });
  });

  it("is signed in the way the relay can check", async () => {
    expect(await verifySignature(bedroomSignKey, signature, signed)).toBe(true);
    const changed = signed.slice();
    changed[80] = (changed[80] ?? 0) ^ 1;
    expect(await verifySignature(bedroomSignKey, signature, changed)).toBe(false);
  });

  it("is refused without an error when the signature is not DER", async () => {
    // The length covers the extra byte, so only the numbers inside show it.
    const trailing = concat(Uint8Array.of(0x30, (signature[1] ?? 0) + 1), signature.slice(2), new Uint8Array(1));
    const broken = [new Uint8Array(), signature.slice(1), signature.slice(0, -1), concat(signature, new Uint8Array(1)), trailing];
    for (const bytes of broken) expect(await verifySignature(bedroomSignKey, bytes, signed)).toBe(false);
    expect(await verifySignature(new Uint8Array(91), signature, signed)).toBe(false);
  });

  it("does not fit another purpose", () => {
    expect(signedContext("roster", frame)).not.toEqual(signedContext("session", frame));
  });
});
