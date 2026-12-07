import { expect, type Page, test } from "@playwright/test";

// Chart lines LIVE for every trader (user 7 Dec 2026: "I should be able to place live orders for all traders with line
// strategy"): a LIVE line is armed with one click, never a typed word; the ticket shows each account taking it LIVE and
// the rupee risk first. A live PAPER day from stored answers only: nothing reaches a server or a broker.

const DAY = "2026-12-02";
const hhmm = (m: number) => `${String(Math.floor(m / 60)).padStart(2, "0")}:${String(m % 60).padStart(2, "0")}`;
const spot = (m: number) => 25780 - (m - 555) * 0.9;

async function mock(page: Page) {
  const errors: string[] = [];
  page.on("pageerror", (e) => errors.push(e.message));
  const json = (body: unknown, status = 200) => ({ status, contentType: "application/json", body: JSON.stringify(body) });
  const index: [string, number][] = [];
  for (let m = 555; m <= 929; m++) index.push([hhmm(m), spot(m)]);
  const series: unknown[] = [];
  for (let s = 555 * 60; s <= 929 * 60; s += 30) {
    const m = Math.floor(s / 60), t = `${hhmm(m)}:${String(s % 60).padStart(2, "0")}`;
    series.push([t, spot(m), spot(m) + 30, 11.9e6 + s, Math.round(spot(m) / 50) * 50, 9e6, 8e6, 20000, 15000, 0.9]);
  }
  const rows: unknown[] = [];
  for (let k = 25000; k <= 26500; k += 50) rows.push([k, 4e6, 3.9e6, 5e6, 5.1e6]);
  await page.route("**/api/**", async (route) => {
    const p = new URL(route.request().url()).pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (p === "/api/me") return route.fulfill(json({ mode: "none", user: "local-owner", operator: true }));
    if (p === "/api/status") return route.fulfill(json({ session: null, status: "NO_SESSION", mode: "PAPER", date: null, killSwitches: [], strategy: {}, openPositions: [], closedPositions: [] }));
    if (p === "/api/sessions") return route.fulfill(json([]));
    if (p === "/api/oi-tape/days") return route.fulfill(json([DAY]));
    if (p === "/api/surges") {
      return route.fulfill(json({ date: DAY, underlyings: [{ underlying: "NIFTY", index, volume: [], surges: [], historyAvailable: true, futuresExpiry: "2026-12-29", optionsExpiry: "2026-12-08" }] }));
    }
    if (p === "/api/oi-tape") return route.fulfill(json({ date: DAY, underlying: "NIFTY", expiry: "2026-12-08", futuresExpiry: "2026-12-29", strikeStep: 50, band: 5, stepSeconds: 30, complete: true, series }));
    if (p === "/api/oi-tape/strikes") {
      return route.fulfill(json({ date: DAY, underlying: "NIFTY", at: "15:29:00", from: "15:24:00", spot: 25650.5, atm: 25650, strikeStep: 50, rows, extras: false, prints: 5 }));
    }
    return route.fulfill(json({ message: "not mocked" }, 404));
  });
  return errors;
}

const TARGETS = [
  { accountId: 1, account: "ZERODHA-1", broker: "ZERODHA", mode: "LIVE", outcome: "LIVE", maxLots: 1, why: "follower-risk-v29" },
  { accountId: 21, account: "Ravali Kotak Neo 2", broker: "KOTAK_NEO", mode: "LIVE", outcome: "LIVE", maxLots: 1, why: "follower-risk-v29" },
  { accountId: 36, account: "myzerodha", broker: "ZERODHA", mode: "LIVE", outcome: "LIVE", maxLots: 1, why: "follower-risk-v30" },
  { accountId: 37, account: "myzerodha paper", broker: "PAPER", mode: "PAPER", outcome: "PAPER", maxLots: null, why: "a paper book" },
];

async function mockLive(page: Page) {
  const errors = await mock(page);
  const posts: { url: string; body: unknown }[] = [];
  const json = (body: unknown) => ({ status: 200, contentType: "application/json", body: JSON.stringify(body) });
  // registered after mock(): Playwright tries the newest route first, so these answers win
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const url = new URL(req.url()), p = url.pathname;
    if (req.method() === "POST" && p === "/api/chart-lines/chart-orders") {
      posts.push({ url: p, body: req.postDataJSON() });
      return route.fulfill(json({ id: 9, underlying: "NIFTY", side: "CE", status: "ARMED", orders: [] }));
    }
    if (p === "/api/status") {
      return route.fulfill(json({ session: 1292, status: "RUNNING", mode: "PAPER", date: DAY, killSwitches: [], openPositions: [], closedPositions: [],
        strategy: { "NIFTY · chart-line": { time: "15:29", spot: 25470, CE: "IDLE", PE: "IDLE", state: { direction: 0, participation: 0, structure: 0, continuation: 0, regime: "RANGE", label: "range" } } } }));
    }
    if (p === "/api/chart-lines/chart-orders") return route.fulfill(json({ account: "Live set", mode: "PAPER", canArm: true, canExit: true, engine: { running: true, lastSeen: null }, orders: [] }));
    if (p === "/api/chart-lines/manual/quote") return route.fulfill(json({ symbol: "NIFTY 25500 CE 08 DEC 26", lotSize: 65, ask: 120, bid: 119, spot: 25470 }));
    if (p === "/api/chart-lines/preview") {
      return route.fulfill(json({ targets: url.searchParams.get("mode") === "LIVE" ? TARGETS
        : TARGETS.map((t) => (t.outcome === "LIVE" ? { ...t, outcome: "NONE", maxLots: null, why: "a PAPER line reaches paper books only" } : t)) }));
    }
    if (p === "/api/execution/manual/accounts") return route.fulfill(json([]));
    return route.fallback();
  });
  return { errors, posts };
}

test.describe("desktop, live day", () => {
  test.use({ viewport: { width: 1600, height: 900 }, isMobile: false, hasTouch: false });
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });

  test("a LIVE line is armed with one click once its accounts and risk show; nothing is typed", async ({ page }) => {
    const { errors, posts } = await mockLive(page);
    await page.goto("/index/NIFTY");
    await page.getByRole("button", { name: "Draw Buy CE" }).click();
    const svg = (await page.locator('svg[aria-roledescription="chart"]').boundingBox())!;
    await page.mouse.click(svg.x + 160, svg.y + 200);
    const arm = page.getByRole("button", { name: /^Arm/ });
    await expect(arm).toHaveText("Arm");

    await page.getByRole("radio", { name: "LIVE" }).check();
    await expect(page.getByRole("textbox", { name: /LIVE/ })).toHaveCount(0);           // no typed word
    await expect(page.getByText("LIVE ZERODHA-1 · ZERODHA · at most 1 lot")).toBeVisible();
    await expect(page.getByText("LIVE Ravali Kotak Neo 2 · KOTAK_NEO · at most 1 lot")).toBeVisible();
    await expect(page.getByText("LIVE myzerodha · ZERODHA · at most 1 lot")).toBeVisible();
    await expect(page.getByText(/real-money risk across the LIVE accounts: up to ₹/)).toBeVisible();
    await expect(arm).toHaveText(/^Arm LIVE · risk up to ₹[\d,]+$/);
    await expect(arm).toBeEnabled();
    await page.screenshot({ path: "e2e-out/chart_line_live_ticket.png" });
    await arm.click();
    await expect.poll(() => posts.length).toBe(1);
    const body = posts[0].body as Record<string, unknown>;
    expect(posts[0].url).toBe("/api/chart-lines/chart-orders");
    expect(body.mode).toBe("LIVE");
    expect(body.confirm).toBe("LIVE");
    expect(body.confirmedRisk).toBeGreaterThan(0);
    expect(errors).toEqual([]);
  });

  test("a PAPER line sends no LIVE confirm", async ({ page }) => {
    const { errors, posts } = await mockLive(page);
    await page.goto("/index/NIFTY");
    await page.getByRole("button", { name: "Draw Buy CE" }).click();
    const svg = (await page.locator('svg[aria-roledescription="chart"]').boundingBox())!;
    await page.mouse.click(svg.x + 160, svg.y + 200);
    await page.getByRole("button", { name: "Arm", exact: true }).click();
    await expect.poll(() => posts.length).toBe(1);
    const body = posts[0].body as Record<string, unknown>;
    expect(body.mode).toBe("PAPER");
    expect(body.confirm).toBeUndefined();
    expect(errors).toEqual([]);
  });
});
