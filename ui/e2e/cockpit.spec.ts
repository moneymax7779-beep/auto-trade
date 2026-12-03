import { expect, type Page, test } from "@playwright/test";
import { ACCOUNTS } from "./mocks";

// The index cockpit (2 Dec 2026, user: "build it into the real page"): the tape on top, the chart and OI tape on the
// left, the side column (position, trade, strategies, market read, day context, details) on the right. A live NIFTY
// session from stored answers only: nothing reaches a server or a broker.

const DAY = "2026-12-02";
const hhmm = (m: number) => `${String(Math.floor(m / 60)).padStart(2, "0")}:${String(m % 60).padStart(2, "0")}`;

const VIEW = (ce: string, pe: string) => ({
  time: "14:13", spot: 25599.25, CE: ce, PE: pe,
  state: { direction: -0.4, participation: 0.6, structure: -0.2, continuation: 0.1, regime: "TREND_DOWN", label: "down" },
  volatility: { atmIvPct: 14.89, ivTrend: "FLAT", vix: 16.04, vixPercentile252d: 70.63, futuresRvol: 1.35, dte: 4 },
  cas: { phase: "OPEN" },
});
const POS = (over: Record<string, unknown>) => ({
  underlying: "NIFTY", strategy: "oi-burst-cross", leg: "", side: "PE", symbol: "NIFTY 25700 PE 08 DEC 26", state: "CLOSED",
  quantity: 0, boughtQuantity: 650, lotSize: 65, averageCost: 207.73, stages: ["CONFIRMED"], net: 69100, exitReason: "PREEMPTED",
  exitPrice: 234.15, premiumPaid: 135024, opened: "09:18:04", closed: "11:30:02", ...over,
});

// the chart-line strategy reads no market: NaN gauges (null in JSON), regime CHART_LINE (3 Dec 2026)
const EMPTY_READ = { direction: null, participation: null, structure: null, continuation: null, regime: "CHART_LINE", label: null };
const LAST = (strategy: string, state: unknown) => ({ underlying: "NIFTY", strategy_id: strategy, t: "15:40:00", spot: 25648.5,
  ce_stage: "WATCH", pe_stage: "WATCH", ce_scores: { early: 0.2 }, pe_scores: { early: 0.1 }, state, orders: null });

async function mock(page: Page, opts: { member?: boolean; replay?: boolean; past?: boolean } = {}) {
  const errors: string[] = [];
  page.on("pageerror", (e) => errors.push(e.message));
  const json = (body: unknown, status = 200) => ({ status, contentType: "application/json", body: JSON.stringify(body) });
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    const p = url.pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (req.method() !== "GET") return route.fulfill(json({}));
    if (p === "/api/me") return route.fulfill(json(opts.member ? { mode: "oidc", user: "m", operator: false, fullView: true } : { mode: "none", user: "local-owner", operator: true }));
    if (p === "/api/execution/me") return route.fulfill(json({ user: "owner", admin: true, tenants: [{ id: 1, name: "Owner", role: "OWNER", mayAct: true, manages: true, canStop: true }] }));
    if (p === "/api/execution/accounts") return route.fulfill(json(ACCOUNTS));
    if (p === "/api/status") {
      if (opts.past) return route.fulfill(json({ session: null, status: "NO_SESSION", mode: "PAPER", date: null, killSwitches: [], strategy: {}, openPositions: [], closedPositions: [] }));
      if (opts.replay) {
        // a replay at 10:00:30 whose snapshot carries no VIX: the tape must not fall back to the day's close
        const v = { ...VIEW("WATCH", "WATCH"), volatility: { atmIvPct: 14.89 } };
        return route.fulfill(json({ session: 1300, status: "RUNNING", mode: "PAPER_REPLAY", date: DAY, lastEvent: "10:00:30", killSwitches: [],
          strategy: { "NIFTY · ma-cross": v }, openPositions: [], closedPositions: [] }));
      }
      return route.fulfill(json({ session: 1292, status: "RUNNING", mode: "PAPER", date: DAY, killSwitches: [],
        // chart-line first: the market read must come from a strategy that reads the market
        strategy: { "NIFTY · chart-line": { ...VIEW("IDLE", "IDLE"), state: EMPTY_READ }, "NIFTY · ma-cross": VIEW("WATCH", "WATCH"), "NIFTY · oi-burst-cross": VIEW("ARMED", "WATCH"), "NIFTY · expiry-trend-rider": VIEW("IDLE", "IDLE"),
          "SENSEX · ma-cross": VIEW("WATCH", "WATCH") },
        openPositions: [POS({ strategy: "ma-cross", state: "OPEN", quantity: 650, net: 4200, exitReason: null, exitPrice: null, bid: 214.1, value: 139165, closed: null, opened: "13:02:11", symbol: "NIFTY 25600 PE 08 DEC 26", averageCost: 207.6 })],
        closedPositions: [POS({}), POS({ net: 40000, averageCost: 215.77, premiumPaid: 140250.5, exitPrice: 227.86, opened: "09:21:30", closed: "15:15:00", exitReason: "FLAT_BY" })] }));
    }
    if (p === "/api/sessions" && opts.past) return route.fulfill(json([{ id: 1294, account: "PAPER-1", mode: "PAPER_LIVE", session_date: DAY, status: "ENDED" }]));
    if (p === "/api/sessions/1294/last-decisions") {
      return route.fulfill(json([LAST("chart-line", EMPTY_READ), LAST("ma-cross", { direction: 35, participation: 60, structure: -20, continuation: 10, regime: "TREND_UP", label: "up" })]));
    }
    if (p === "/api/sessions/1294/positions") return route.fulfill(json([]));
    if (p === "/api/sessions" || p === "/api/oi-tape/days") return route.fulfill(json([]));
    if (p === "/api/alerts") return route.fulfill(json({ active: [] }));
    if (p === "/api/day-context") {
      return route.fulfill(json({ date: DAY, underlying: "NIFTY", vix: [["09:15", 15.73], ["09:59", 15.91], ["10:30", 16.6], ["15:29", 17.2]],
        vixDay: { open: 15.73, last: 17.2, percentile1y: 68, prevClose: 15.6, historyDays: 250 },
        index: { open: 25801, high: 25816, low: 25545, last: 25599.25, lastAt: "14:13:00", prevClose: 25893, gapPct: -0.36 },
        expectedMoveVix: 256, shape: { range: 271, bodyPct: 48, rangeVsExpected: 1.06, direction: "down", type: "mixed", final: false },
        expiry: { expiry: "2026-12-08", calendarDays: 6, expiryDay: false }, straddle: [["09:20", 429.05, 25700, 16.0]],
        participants: [{ who: "FII", asOf: "2026-12-01", indexFutLongPct: 23.9, indexFutLongPctChange: 0.2, indexCallNet: 0, indexPutNet: 0 }] }));
    }
    if (p === "/api/levels") {
      return route.fulfill(json({ date: DAY, underlying: "NIFTY", tolerancePct: 0.04, zones: [], lines: { vwap: [], ema20: [] },
        levels: [{ name: "ORH", group: "today", price: 25810, from: "09:30" }, { name: "ORL", group: "today", price: 25655, from: "09:30" }] }));
    }
    if (p === "/api/pcr") return route.fulfill(json({ date: DAY, underlying: "NIFTY", expiry: "2026-12-08", contracts: 82, series: [["09:15:00", 1.05, 1, 1], ["14:13:00", 0.65, 6.6e7, 1.0e8]] }));
    if (p === "/api/surges") {
      const index: [string, number][] = [];
      for (let m = 555; m <= 853; m++) index.push([hhmm(m), 25800 - (m - 555) * 0.67]);
      return route.fulfill(json({ date: DAY, underlyings: [{ underlying: "NIFTY", index, volume: [], surges: [], historyAvailable: true, futuresExpiry: "2026-12-29", optionsExpiry: "2026-12-08" }] }));
    }
    return route.fulfill(json({ message: "not mocked" }, 404));
  });
  return errors;
}

test.describe("desktop", () => {
  test.use({ viewport: { width: 1536, height: 960 }, isMobile: false, hasTouch: false });
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });

  test("the tape, the day context, the chart across the page and the cards under it", async ({ page }) => {
    const errors = await mock(page);
    await page.goto("/index/NIFTY");
    const tape = page.getByRole("region", { name: "NIFTY now" });
    await expect(tape).toContainText("25,599.25");
    await expect(tape).toContainText("−293.75 (−1.13 %)");            // against the previous close 25,893
    await expect(tape).toContainText("live · 14:13");
    await expect(tape).toContainText("14.9 %");                       // ATM IV
    await expect(tape).toContainText("16.04");                        // VIX
    await expect(tape).toContainText("0.65");                         // PCR now
    await expect(tape).toContainText("/ 1.05");
    await expect(tape).toContainText("1.35 ×");                       // futures RVOL
    await expect(tape).toContainText("1 open");
    await expect(tape).toContainText("OR 25,655–25,810");
    await tape.screenshot({ path: "e2e-out/cockpit_tape.png" });
    expect((await tape.boundingBox())!.height).toBeLessThan(110);   // one row at 1536 px: it follows the page

    const side = page.getByRole("complementary", { name: /NIFTY: position and trade/ });
    const bottom = page.getByRole("region", { name: "NIFTY: market read and PCR" });
    await expect(side).toBeVisible();
    await expect(side).toContainText("NIFTY 25600 PE");                // the open one
    await expect(side).toContainText("Closed today");
    await expect(side).toContainText("+12.7%");                        // 207.73 → 234.15
    await expect(side).toContainText("+5.6%");
    await expect(page.getByRole("main")).toContainText("Strategies on NIFTY");
    await expect(page.getByRole("main")).toContainText("Idle on both sides: ETR, CHT");
    await expect(bottom).toContainText("Market read");
    await expect(page.getByRole("region", { name: "Day context · NIFTY" })).toContainText("Gap at the open");
    await expect(bottom.getByText("Volatility regime · closing auction · PCR")).toBeVisible();

    // no side column (user 3 Dec 2026: "I don't want right panel ... make it full size"): the chart spans the page and
    // the cards follow it
    const chart = page.locator('svg[aria-roledescription="chart"]');
    await expect(chart).toBeVisible();
    const c = (await chart.boundingBox())!, s = (await side.boundingBox())!;
    expect(c.width).toBeGreaterThan(page.viewportSize()!.width * 0.85);
    expect(s.y).toBeGreaterThan(c.y + c.height);
    expect(s.width).toBeGreaterThan(page.viewportSize()!.width * 0.9);

    // the tape stays under the header while the page scrolls
    await page.mouse.wheel(0, 0);
    await page.evaluate(() => window.scrollTo(0, 1200));
    const header = (await page.locator("header").first().boundingBox())!;
    const t = (await tape.boundingBox())!;
    expect(t.y).toBeGreaterThanOrEqual(header.y + header.height - 1);
    expect(t.y).toBeLessThan(header.y + header.height + 12);
    await page.evaluate(() => window.scrollTo(0, 0));
    await page.screenshot({ path: "e2e-out/cockpit_desktop.png", fullPage: true });
    expect(errors).toEqual([]);
  });

  test("the chart settings close to one line and open again, remembered", async ({ page }) => {
    const errors = await mock(page);
    await page.goto("/index/NIFTY");
    const fold = page.getByRole("button", { name: /Chart settings/ });
    await expect(fold).toHaveAttribute("aria-expanded", "false");       // closed at first
    await expect(fold).toContainText("trades shown (3)");
    await expect(fold).toContainText("surges all ≥ 5×");
    await expect(page.getByRole("group", { name: "Chart levels" })).toHaveCount(0);
    await fold.click();
    await expect(fold).toHaveAttribute("aria-expanded", "true");
    await expect(page.getByRole("group", { name: "Chart levels" })).toBeVisible();
    await expect(page.getByRole("group", { name: "Flow filter" })).toBeVisible();
    await page.reload();
    await expect(page.getByRole("button", { name: /Chart settings/ })).toHaveAttribute("aria-expanded", "true");
    await page.getByRole("button", { name: /Chart settings/ }).click();
    await expect(page.getByRole("group", { name: "Chart levels" })).toHaveCount(0);
    expect(errors).toEqual([]);
  });

  test("a replay's tape shows only what was known by its clock", async ({ page }) => {
    const errors = await mock(page, { replay: true });
    await page.goto("/index/NIFTY");
    const tape = page.getByRole("region", { name: "NIFTY now" });
    await expect(tape).toContainText("replay · 10:00");
    await expect(tape).toContainText("15.91");                         // VIX at 09:59, the last minute closed by 10:00:30
    await expect(tape).not.toContainText("17.20");                     // never the replayed day's close
    await expect(tape).not.toContainText("H 25,816");                  // nor its range
    await expect(tape).toContainText("1.05");                          // PCR known by then (09:15), not the 14:13 0.65
    await expect(tape).not.toContainText("0.65");
    // the PCR panel under Details too (review 2 Dec 2026: it drew the replayed day's whole curve)
    await page.getByText("Volatility regime · closing auction · PCR").click();
    const pcr = page.getByRole("heading", { name: "PCR · NIFTY" }).locator("xpath=ancestor::section[1]");
    await expect(pcr).toContainText("now 1.05 at 09:15");
    await expect(pcr).not.toContainText("0.65");
    expect(errors).toEqual([]);
  });

  // user 3 Dec 2026, marked on screenshots: no side column; the day context at the top, the chart, the position, the
  // OI tape and ladder, then the session and the strategies, and the market read and PCR at the bottom
  const heads = async (page: Page) => (await page.locator("main section > header h2, main details > summary > span:first-child").allInnerTexts())
    .map((h) => h.split("\n")[0]);
  const top = async (page: Page, name: string | RegExp) => (await page.getByRole("heading", { name }).first().boundingBox())!.y;
  test("page order: day context on top, market read and PCR at the bottom; never chart-line's empty read", async ({ page }) => {
    const errors = await mock(page);
    await page.goto("/index/NIFTY");
    const context = page.getByRole("region", { name: "Day context · NIFTY" });
    await expect(context).toContainText("Gap at the open");
    await expect(page.getByRole("complementary", { name: /NIFTY: position and trade/ })).toContainText("Position");
    await expect(page.getByRole("main")).toContainText("Strategies on NIFTY");
    const h = await heads(page);
    const at = (t: string) => h.findIndex((x) => x.startsWith(t));
    expect(at("Day context")).toBe(0);
    expect(at("Day context")).toBeLessThan(at("NIFTY · futures surges"));
    expect(at("Position")).toBeGreaterThan(at("NIFTY · futures surges"));
    // the strategies after the OI tape and ladder (user 3 Dec 2026)
    expect(at("Strategies on NIFTY")).toBeGreaterThan(at("NIFTY · OI tape"));
    expect(at("Market read")).toBe(h.length - 2);
    expect(at("Volatility regime · closing auction · PCR")).toBe(h.length - 1);
    expect(await top(page, "Day context · NIFTY")).toBeLessThan(await top(page, /futures surges and OI flow/));
    expect(await top(page, "Market read")).toBeGreaterThan(await top(page, /OI tape/));
    const market = page.getByRole("region", { name: "NIFTY: market read and PCR" }).locator("section").first();
    await expect(market).toContainText("14:13 IST · down · TREND_DOWN");
    await expect(market).not.toContainText("CHART_LINE");
    await expect(market).not.toContainText("Day context");
    // the seven context tiles in one row of equal height; the four gauges in one row
    const tiles = context.locator("[data-day-context] > div");
    await expect(tiles).toHaveCount(7);
    const r = await tiles.evaluateAll((els) => els.map((e) => { const b = e.getBoundingClientRect(); return [Math.round(b.top), Math.round(b.height)]; }));
    expect(new Set(r.map((x) => x.join())).size).toBe(1);
    const gauges = await market.getByText(/^(Direction|Structure|Participation|Continuation)$/).evaluateAll((els) => els.map((e) => Math.round(e.getBoundingClientRect().top)));
    expect(new Set(gauges).size).toBe(1);
    await page.evaluate(() => window.scrollTo(0, 0));
    await page.screenshot({ path: "e2e-out/cockpit_side_live.png", fullPage: true });
    expect(errors).toEqual([]);
  });

  test("an earlier day: the same order, the read from a strategy that read the market", async ({ page }) => {
    const errors = await mock(page, { past: true });
    await page.goto(`/index/NIFTY?date=${DAY}`);
    await expect(page.getByRole("complementary", { name: /NIFTY: how the day ended/ })).toContainText("How each strategy ended on NIFTY");
    await expect(page.getByRole("region", { name: "Day context · NIFTY" })).toContainText("Gap at the open");
    const h = await heads(page);
    expect(h[0]).toBe("Day context · NIFTY");
    expect(h.slice(-2)).toEqual(["Market read", "PCR through the day"]);
    expect(h.indexOf("Session")).toBeLessThan(h.indexOf("How each strategy ended on NIFTY"));
    const tapeAt = h.findIndex((x) => x.startsWith("NIFTY · OI tape"));
    expect(h.indexOf("Session")).toBeGreaterThan(tapeAt);
    expect(h.indexOf("How each strategy ended on NIFTY")).toBeGreaterThan(tapeAt);
    const market = page.getByRole("region", { name: "NIFTY: market read and PCR" }).locator("section").first();
    await expect(market).toContainText("15:40 IST · up · TREND_UP");
    await expect(market).toContainText("+35");
    await expect(market).not.toContainText("CHART_LINE");
    await page.evaluate(() => window.scrollTo(0, 0));
    await page.screenshot({ path: "e2e-out/cockpit_side_past.png", fullPage: true });
    expect(errors).toEqual([]);
  });

  test("a member with the full view: no P&L in the tape", async ({ page }) => {
    const errors = await mock(page, { member: true });
    await page.goto("/index/NIFTY");
    const tape = page.getByRole("region", { name: "NIFTY now" });
    await expect(tape).toContainText("25,599.25");
    await expect(tape).not.toContainText("P&L");
    expect(errors).toEqual([]);
  });
});

test("phone: the cards follow the chart and nothing is wider than the phone", async ({ page }, info) => {
  test.skip(info.project.name !== "small-375", "one phone is enough");
  const errors = await mock(page);
  await page.goto("/index/NIFTY");
  await expect(page.getByRole("region", { name: "NIFTY now" })).toContainText("25,599.25");
  const chart = page.locator('svg[aria-roledescription="chart"]');
  const side = page.getByRole("complementary", { name: /NIFTY: position and trade/ });
  await expect(side).toBeVisible();
  expect((await side.boundingBox())!.y).toBeGreaterThan((await chart.boundingBox())!.y);
  const width = page.viewportSize()!.width;
  // the cockpit's own parts (the chart-order desk's Account select is known to be wider: not part of this change)
  // every element of the tape and the side column inside the phone's width (not only their outer boxes)
  const outside = await page.evaluate((w) => [...document.querySelectorAll<HTMLElement>('section[aria-label="NIFTY now"] *, aside *, [aria-label="Day context · NIFTY"] *, section[aria-label="NIFTY: market read and PCR"] *')]
    .filter((e) => e.getBoundingClientRect().width > 0 && e.getBoundingClientRect().right > w + 1)
    .filter((e) => ![...document.querySelectorAll<HTMLElement>("*")].some((p) => p !== e && p.contains(e)
      && getComputedStyle(p).overflowX !== "visible" && p.getBoundingClientRect().right <= w + 1))
    .slice(0, 5).map((e) => `${e.tagName.toLowerCase()} "${(e.textContent ?? "").slice(0, 30)}" right=${Math.round(e.getBoundingClientRect().right)}`), width);
  expect(outside).toEqual([]);
  const sideBox = (await side.boundingBox())!;
  expect(sideBox.x + sideBox.width).toBeLessThanOrEqual(width + 1);
  await page.screenshot({ path: "e2e-out/cockpit_phone.png", fullPage: true });
  expect(errors).toEqual([]);
});
