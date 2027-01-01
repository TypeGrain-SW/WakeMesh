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

  check(key: string, limit: number, now: number): void {
    if (now - this.windowStart >= RATE_WINDOW_MS || now < this.windowStart) {
      this.windowStart = now;
      this.counts = new Map();
    }
    const count = this.counts.get(key) ?? 0;
    if (count >= limit || (count === 0 && this.counts.size >= MAX_KEYS)) {
      const seconds = Math.ceil((this.windowStart + RATE_WINDOW_MS - now) / 1000);
      throw new ApiError(429, "RATE_LIMITED", {}, { "Retry-After": String(seconds) });
    }
    this.counts.set(key, count + 1);
  }
}
