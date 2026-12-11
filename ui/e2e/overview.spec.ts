import { expect, type Page, test } from "@playwright/test";
import { mock } from "./mocks";

// The Overview as a command center (2 Dec 2026, user: "build it into the real page"): the system bar, the key numbers,
// equity with its drawdown, the index cards, every book (real money first), the strategies and the event stream.
// Stored answers only (the accounts and books from mocks.ts): nothing reaches a server or a broker.

const DAY = "2026-12-02";
const VIEW = (ce: string, pe: string, spot = 25599.25) => ({
  time: "14:13", spot, CE: ce, PE: pe,
  state: { direction: -0.4, participation: 0.6, structure: -0.2, continuation: 0.1, regime: "TREND_DOWN", label: "down" },
  volatility: { atmIvPct: 14.89, ivTrend: "FLAT", vix: 16.04 },
});
const POS = (over: Record<string, unknown>) => ({
  underlying: "NIFTY", strategy: "oi-burst-cross", leg: "", side: "PE", symbol: "NIFTY 25700 PE 08 DEC 26", state: "CLOSED",
  quantity: 0, boughtQuantity: 650, lotSize: 65, averageCost: 207.73, stages: ["CONFIRMED"], net: 69100, exitReason: "PREEMPTED",
  exitPrice: 234.15, premiumPaid: 135024, opened: "09:18:04", closed: "11:30:02", ...over,
});

async function overview(page: Page, status: Record<string, unknown> = {}) {
  const errors: string[] = [];
  page.on("pageerror", (e) => errors.push(`${e.message} ${(e.stack ?? "").split("\n").slice(1, 4).join(" | ")}`));
  page.on("console", (m) => { if (m.type() === "error" && /at [A-Z]/.test(m.text())) errors.push(m.text().split("\n").filter((l) => /^\s+at [A-Z]/.test(l)).slice(0, 3).join(" < ")); });
  await mock(page);
  const json = (body: unknown) => ({ status: 200, contentType: "application/json", body: JSON.stringify(body) });
  await page.route("**/api/status", (r) => r.fulfill(json({
    session: 1292, status: "RUNNING", mode: "PAPER_LIVE", date: DAY, feed: "UPSTOX", feedLagSeconds: 0.4, lastEvent: "14:13:05",
    dayPnl: 109110, capital: 1890000, dailyLossLimit: 400000, budgetScale: 3.78, killSwitches: [],
    strategy: { "NIFTY · oi-burst-cross": VIEW("WATCH", "WATCH"), "NIFTY · ma-cross": VIEW("WATCH", "WATCH"),
      "NIFTY · expiry-trend-rider": VIEW("IDLE", "IDLE"), "SENSEX · ma-cross": VIEW("ARMED", "WATCH", 84483.08) },
    openPositions: [],
    closedPositions: [POS({}), POS({ net: 40010, averageCost: 215.77, premiumPaid: 140250.5, exitPrice: 227.86, opened: "09:21:30", closed: "15:15:00", exitReason: "FLAT_BY" })],
    recentRejections: ["10:02:11 SENSEX ma-cross ENTER CE: no quote for the ATM call"], ...status,
  })));
  await page.route("**/api/equity", (r) => r.fulfill(json({
    account: "PAPER-1", riskVersion: "paper-risk.v69", equityMode: true, startingCapital: 500000, equityFrom: "2026-10-07",
    realisedNet: 1390000, equity: 1890000, budgetScale: 3.78, dailyLossLimit: 400000, asOf: DAY,
    days: [{ date: "2026-11-26", equityBefore: 1700000, net: 250000, equityAfter: 1950000 }, { date: "2026-11-27", equityBefore: 1950000, net: -60000, equityAfter: 1890000 }],
  })));
  await page.route("**/api/day-context*", (r) => r.fulfill(json({ date: DAY, underlying: "NIFTY", vix: [], vixDay: { historyDays: 0 },
    index: { open: 25801, high: 25816, low: 25545, last: 25599.25, lastAt: "14:13:00", prevClose: 25893, gapPct: -0.36 },
    expiry: { expiry: "2026-12-08", calendarDays: 6, expiryDay: false } })));
  await page.route("**/api/alerts", (r) => r.fulfill(json({ active: [] })));
  await page.route("**/api/replay-control*", (r) => r.fulfill(json({ paused: false, pausedBecause: null, speed: 20, marketTime: "10:00:30", pauseAt: null, pauseOn: "NONE", pauseOnSymbol: null })));
  await page.route("**/api/cues", (r) => r.fulfill(json({ date: DAY, asOf: "09:10", positioning: [], collector: { running: false },
    features: { giftNiftyLast: 25860, giftNiftyChangePct: -0.2, giftNiftyQuoteAgeMin: 3, giftNiftyMovePct: -0.1, fiiIndexFutLongPct: 23.9,
      fiiIndexFutLongPctChange: 0.2, fiiIndexCallNet: 0, fiiIndexPutNet: 0, clientIndexFutLongPct: 65, proIndexFutLongPct: 49, positioningAgeDays: 1 } })));
  // the market read's inputs: an empty levels set; no OI tape or max pain (they say so instead of drawing)
  await page.route("**/api/levels*", (r) => r.fulfill(json({ date: DAY, underlying: "NIFTY", levels: [], zones: [], lines: { vwap: [], ema20: [] }, tolerancePct: 0.04 })));
  await page.route("**/api/oi-tape/**", (r) => r.fulfill({ status: 404, contentType: "application/json", body: JSON.stringify({ message: "not mocked" }) }));
  await page.route("**/api/oi-tape?*", (r) => r.fulfill({ status: 404, contentType: "application/json", body: JSON.stringify({ message: "not mocked" }) }));
  await page.route("**/api/pcr*", (r) => r.fulfill(json({ date: DAY, underlying: "NIFTY", series: [["09:15:00", 1.05, 1, 1], ["14:13:00", 0.65, 1, 1]] })));
  return errors;
}

test.describe("desktop", () => {
  test.use({ viewport: { width: 1536, height: 960 }, isMobile: false, hasTouch: false });
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });

  test("a person's release of the daily-loss switch overrides the day's limit and says so (10 Dec 2026)", async ({ page }) => {
    await overview(page, { dayPnl: -162472, dailyLossLimit: 154470, killSwitches: ["ACCOUNT:PAPER-1"] });
    await page.goto("/live");
    await expect(page.getByText("overrides today's loss limit (₹1,54,470)")).toBeVisible();
    await expect(page.getByText(/engages again/)).toHaveCount(0);

    await overview(page, { dayPnl: -162472, dailyLossLimit: 154470, killSwitches: [], dailyLossOverriddenBy: "satyacp99" });
    await page.goto("/live");
    await expect(page.getByText(/overridden by satyacp99/)).toContainText("day so far ₹-1,62,472");
  });

  test("the command center: system bar, key numbers, equity, indices, books, strategies, events", async ({ page }) => {
    const errors = await overview(page);
    await page.goto("/live");
    const bar = page.getByRole("region", { name: "System" });
    await expect(bar).toContainText("RUNNING");
    await expect(bar).toContainText("1292");
    await expect(bar).toContainText("0.4 s");
    await expect(bar.getByRole("button", { name: "Kill switch" })).toBeVisible();
    await expect(bar.getByRole("button", { name: "Exit all" })).toBeVisible();
    // the header (and its More menu) stacks above the sticky system bar (review 2 Dec 2026: the menu slid under it)
    const z = await page.evaluate(() => [document.querySelector("header"), document.querySelector('section[aria-label="System"]')]
      .map((e) => Number(getComputedStyle(e!).zIndex)));
    expect(z[0]).toBeGreaterThan(z[1]);

    const kpis = page.getByRole("region", { name: "Key numbers" });
    await expect(kpis).toContainText("₹19,99,110");                    // 18.9 L capital + 1,09,110 today
    await expect(kpis).toContainText("+299.8 % since 7 Oct");            // from 5 L on 7 Oct
    await expect(kpis).toContainText("from its high +0.0 %");           // today is the new high (19.99 L > 19.5 L)
    await expect(kpis).toContainText("NIFTY +1,09,110");
    // real money is the strip under the key numbers, no longer two tiles in them (user 11 Dec 2026)
    await expect(kpis).not.toContainText("Real money");
    await expect(kpis).not.toContainText("Open risk");
    await expect(page.getByTestId("strip-day")).toHaveText("−₹3,149");  // ZERODHA-1: realised −946 + open −2,203.50
    await expect(kpis).toContainText("2 won · 0 lost · 0 open");

    await expect(page.getByText(/drawdown · largest -3\.1 % \(2026-11-27\)/)).toBeVisible();    // 19.5 L → 18.9 L
    const indices = page.getByRole("region", { name: "Indices" });
    await expect(indices).toContainText("25,599.25");
    await expect(indices).toContainText("TREND_DOWN");
    await expect(indices).toContainText("PCR 0.65");

    await expect(page.getByText("Books · real money first")).toBeVisible();
    await expect(page.getByRole("link", { name: "ZERODHA-1" }).first()).toBeVisible();
    await expect(page.getByRole("heading", { name: "Strategies" })).toBeVisible();
    const stream = page.getByText("Event stream").locator("xpath=ancestor::section[1]");
    await expect(stream).toContainText("EXIT NIFTY 25700 PE");
    await expect(stream).toContainText("+12.7 %");
    await expect(stream).toContainText("no quote for the ATM call");
    await stream.getByRole("button", { name: "refusals" }).click();
    await expect(stream).not.toContainText("no quote for the ATM call");
    await page.screenshot({ path: "e2e-out/overview_desktop.png", fullPage: true });
    expect(errors).toEqual([]);
  });
});

test.describe("replay", () => {
  test.use({ viewport: { width: 1536, height: 960 }, isMobile: false, hasTouch: false });
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });
  test("a running replay never moves the live set's equity", async ({ page }) => {
    const errors = await overview(page, { mode: "PAPER_REPLAY", date: "2026-11-27", capital: 500000, dayPnl: -20000, lastEvent: "10:00:30" });
    await page.goto("/live");
    const kpis = page.getByRole("region", { name: "Key numbers" });
    await expect(kpis).toContainText("₹18,90,000");                     // the live set's last equity, not 5 L − 20 K
    await expect(kpis).toContainText("Day P&L · replay (net)");
    await expect(page.getByText(/drawdown · largest -3\.1 % \(2026-11-27\)/)).toBeVisible();   // no replay point on the curve
    await expect(page.getByText("capital next session ₹18,90,000", { exact: false })).toBeVisible();
    // the replay's own figures say so, and its index cards know only what the clock knew (PCR 1.05 at 09:15, not 0.65 at 14:13)
    await expect(kpis).toContainText("Daily loss limit used · replay");
    await expect(kpis).toContainText("Trades · replay");
    const indices = page.getByRole("region", { name: "Indices" });
    await expect(indices).toContainText("PCR 1.05");
    await expect(indices).not.toContainText("0.65");
    await expect(indices).toContainText("replay P&L");
    expect(errors).toEqual([]);
  });

  test("a fixed-capital risk file: equity is start + realised, not the fixed capital", async ({ page }) => {
    const errors = await overview(page, { capital: 500000 });
    await page.route("**/api/equity", (r) => r.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({
      account: "PAPER-1", riskVersion: "paper-risk.v9", equityMode: false, startingCapital: 500000, equityFrom: "2026-10-07",
      realisedNet: 1390000, equity: 500000, budgetScale: 1, dailyLossLimit: 100000, asOf: DAY,
      days: [{ date: "2026-11-26", equityBefore: 1700000, net: 250000, equityAfter: 1950000 }, { date: "2026-11-27", equityBefore: 1950000, net: -60000, equityAfter: 1890000 }] }) }));
    await page.goto("/live");
    const kpis = page.getByRole("region", { name: "Key numbers" });
    await expect(kpis).toContainText("₹19,99,110");                     // 5 L + 13.9 L realised + 1,09,110 today, not 5 L + today
    await expect(page.getByText(/drawdown · largest -3\.1 % \(2026-11-27\)/)).toBeVisible();   // no fall to 5 L on the curve
    await expect(page.getByText("capital this session ₹5,00,000", { exact: false })).toBeVisible();   // sizing stays fixed
    expect(errors).toEqual([]);
  });

  test("events and counts: an unfilled entry is no trade, a whole-minute refusal keeps its time, a short reads SELL", async ({ page }) => {
    const errors = await overview(page, {
      closedPositions: [POS({}),
        POS({ symbol: "NIFTY 25600 CE 08 DEC 26", side: "CE", quantity: 0, boughtQuantity: 0, net: 0, exitReason: "ENTRY_NOT_FILLED", exitPrice: null, opened: "10:05", closed: "10:06" }),
        POS({ symbol: "NIFTY 26000 CE 08 DEC 26", side: "CE", direction: "SHORT", averageCost: 100, exitPrice: 80, net: 1300, opened: "12:00", closed: "12:30:10", exitReason: "TARGET" })],
      recentRejections: ["10:05 SENSEX ma-cross ENTER CE: whole-minute refusal", "09:59:59 NIFTY ma-cross ENTER PE: earlier refusal"],
    });
    await page.goto("/live");
    const kpis = page.getByRole("region", { name: "Key numbers" });
    await expect(kpis).toContainText("2 won · 0 lost · 0 open");        // the unfilled entry is neither a trade nor a loss
    const stream = page.getByText("Event stream").locator("xpath=ancestor::section[1]");
    await expect(stream).toContainText("SELL NIFTY 26000 CE");
    await expect(stream).toContainText("COVER NIFTY 26000 CE");
    await expect(stream).toContainText("+20.0 %");                        // sold at 100, bought back at 80
    await expect(stream).not.toContainText("NIFTY 25600 CE");             // never filled: no BUY, no EXIT
    const lines = await stream.locator("li").allTextContents();
    const whole = lines.findIndex((l) => l.includes("whole-minute refusal")), earlier = lines.findIndex((l) => l.includes("earlier refusal"));
    expect(lines[whole]).toContain("10:05:00");
    expect(whole).toBeGreaterThanOrEqual(0);
    expect(whole).toBeLessThan(earlier);                                  // 10:05:00 is newer than 09:59:59
    expect(errors).toEqual([]);
  });
});

test("phone: the command center stacks and nothing is wider than the phone", async ({ page }, info) => {
  test.skip(info.project.name !== "small-375", "one phone is enough");
  const errors = await overview(page);
  await page.goto("/live");
  await expect(page.getByRole("region", { name: "Key numbers" })).toContainText("₹19,99,110");
  const width = page.viewportSize()!.width;
  const outside = await page.evaluate((w) => [...document.querySelectorAll<HTMLElement>('section[aria-label="System"] *, section[aria-label="Key numbers"] *, section[aria-label="Indices"] *')]
    .filter((e) => e.getBoundingClientRect().width > 0 && e.getBoundingClientRect().right > w + 1)
    .filter((e) => ![...document.querySelectorAll<HTMLElement>("*")].some((p) => p !== e && p.contains(e)
      && getComputedStyle(p).overflowX !== "visible" && p.getBoundingClientRect().right <= w + 1))
    .slice(0, 5).map((e) => `${e.tagName.toLowerCase()} "${(e.textContent ?? "").slice(0, 30)}" right=${Math.round(e.getBoundingClientRect().right)}`), width);
  expect(outside).toEqual([]);
  await page.screenshot({ path: "e2e-out/overview_phone.png", fullPage: true });
  expect(errors).toEqual([]);
});
