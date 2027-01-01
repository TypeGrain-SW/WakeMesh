import { ApiError } from "./http";
import { RATE_WINDOW_MS } from "./limits";

const MAX_KEYS = 1000;

/**
 * Counts requests in a fixed window. It lives in memory: the object leaves memory only when nobody calls it, and
 * then there is nothing to limit.
 */
export class RateLimiter {
  private windowStart = 0;
  private counts = new Map<string, number>();

  constructor(private readonly limit: number) {}

  check(key: string, now: number): void {
    if (now - this.windowStart >= RATE_WINDOW_MS || now < this.windowStart) {
      this.windowStart = now;
      this.counts = new Map();
    }
    const count = this.counts.get(key) ?? 0;
    if (count >= this.limit) {
      const seconds = Math.ceil((this.windowStart + RATE_WINDOW_MS - now) / 1000);
      throw new ApiError(429, "RATE_LIMITED", {}, { "Retry-After": String(seconds) });
    }
    // Forgets the oldest key. Refusing a new one would let a crowd of strangers lock the members out.
    if (count === 0 && this.counts.size >= MAX_KEYS) this.counts.delete(this.counts.keys().next().value ?? "");
    this.counts.set(key, count + 1);
  }
}

/** One subscriber has a whole IPv6 network of /64, so its addresses count together. */
export function networkOf(address: string | null): string {
  if (address === null || !address.includes(":")) return String(address);
  const [head = "", tail] = address.split("::");
  const start = head === "" ? [] : head.split(":");
  const end = tail ? tail.split(":") : [];
  const zeros = tail === undefined ? 0 : Math.max(0, 8 - start.length - end.length);
  const groups = [...start, ...Array<string>(zeros).fill("0"), ...end];
  return groups.slice(0, 4).map((group) => parseInt(group, 16).toString(16)).join(":");
}
