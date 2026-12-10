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
  volatility: { atmIvPct: 14.89, ivTrend: "FLAT", vix: 16.04, vixPercentile252d: 70.63, futuresRvol: 1.35, gexShare: -0.12, dte: 4 },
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

// one LIVE manual account whose LIVE buy is blocked (the screenshot of 7 Dec 2026)
const MANUAL = { id: 5, name: "ZERODHA-1", broker: "ZERODHA", mode: "LIVE", liveSwitch: true, canBuy: true, canExit: true,
  liveBlocked: "its risk file follower-risk.v23.yaml does not list manual as a LIVE strategy", blocked: null, lots: 1, open: [] };

// the same account trading PAPER, its buy open (review 7 Dec 2026: the confirm card says how it chose)
const PAPER_MANUAL = { ...MANUAL, mode: "PAPER", liveSwitch: false, liveBlocked: null };
const QUOTE = { underlying: "NIFTY", side: "CE", spot: 25599, symbol: "NIFTY 25600 CE 08 DEC 26", strike: 25600, expiry: "2026-12-08",
  lotSize: 65, bid: 119, ask: 120, spreadPct: 0.8, candidates: [], lots: 2, quantity: 130, cost: 15600, riskPerLot: 1950, risk: 3900,
  riskBudget: 4000, riskPct: 2, capital: 200000, sizing: "2 lots", stopPct: 25, targetDelta: 0.55, delta: 0.54, gamma: 0.0012,
  iv: 0.149, thetaPerLotPerDay: -900, zeroDte: false, strikes: [] };

async function mock(page: Page, opts: { member?: boolean; replay?: boolean; past?: boolean; manual?: boolean | "paper" } = {}) {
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
    const manual = opts.manual === "paper" ? PAPER_MANUAL : MANUAL;
    if (p === "/api/execution/manual/accounts" && opts.manual) return route.fulfill(json([manual]));
    if (p === "/api/execution/accounts/5/manual" && opts.manual) return route.fulfill(json({ ...manual, killSwitch: null, orders: [] }));
    if (p === "/api/execution/accounts/5/manual/auto-quote" && opts.manual) return route.fulfill(json(QUOTE));
    if (p === "/api/status") {
      if (opts.past) return route.fulfill(json({ session: null, status: "NO_SESSION", mode: "PAPER", date: null, killSwitches: [], strategy: {}, openPositions: [], closedPositions: [] }));
      if (opts.replay) {
        // a replay at 10:00:30 whose snapshot carries no VIX: the tape must not fall back to the day's close
        // gexShare 0.083 at 10:00: above obc-v31's 0.06 PE veto, inside its 09:21-11:00 entries
        const v = { ...VIEW("WATCH", "WATCH"), time: "10:00", volatility: { atmIvPct: 14.89, gexShare: 0.083 } };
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
    await expect(tape).toContainText("GEX−0.12");                     // the GEX chip all day, no side
    await expect(tape).not.toContainText("obc PE off");               // 14:13: after obc-v31's entry window
    await expect(tape).toContainText("1 open");
    await expect(tape).toContainText("OR 25,655–25,810");
    await tape.screenshot({ path: "e2e-out/cockpit_tape.png" });
    expect((await tape.boundingBox())!.height).toBeLessThan(110);   // one row at 1536 px: it follows the page
    // ... and every chip on it (two rows measured 108 px and passed the height check; review 10 Dec 2026)
    const rowTop = async (label: string) => (await tape.getByText(label, { exact: true }).boundingBox())!.y;
    // GEX is last: on a full tape (P&L, a long status) it may wrap alone; the core chips never
    for (const chip of ["RVOL"]) expect(Math.abs((await rowTop(chip)) - (await rowTop("Exp")))).toBeLessThan(4);

    const side = page.getByRole("complementary", { name: "NIFTY: position" });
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

  // user 7 Dec 2026: "Move Manual trade to the single line above the chart"
  test("the manual trade is one line right above the chart; a blocked buy says why", async ({ page }) => {
    const errors = await mock(page, { manual: true });
    await page.goto("/index/NIFTY");
    const line = page.getByRole("region", { name: "Manual trade · NIFTY" });
    await expect(line.getByRole("button", { name: "BUY NIFTY CE" })).toBeDisabled();
    await expect(line).toContainText("LIVE · real money");
    await expect(line).toContainText("LIVE buy blocked: its risk file follower-risk.v23.yaml");
    await expect(page.getByRole("heading", { name: /^Manual trade/ })).toHaveCount(0);      // no panel of its own any more
    // one row: the label, the account, the badge and the three buttons share a line
    const tops = await line.locator("b, select, span, button").evaluateAll((els) =>
      els.filter((e) => e.closest("[data-manual-line] > div > div") && e.parentElement === e.closest("[data-manual-line] > div > div"))
        .map((e) => e.getBoundingClientRect()).filter((r) => r.height > 0).map((r) => Math.round(r.top + r.height / 2)));
    expect(tops.length).toBeGreaterThanOrEqual(7);
    expect(Math.max(...tops) - Math.min(...tops)).toBeLessThanOrEqual(4);
    // between the chart settings and the chart
    const box = (await line.boundingBox())!;
    expect(box.y).toBeGreaterThan((await page.getByRole("button", { name: /Chart settings/ }).boundingBox())!.y);
    expect(box.y + box.height).toBeLessThanOrEqual((await page.locator('svg[aria-roledescription="chart"]').first().boundingBox())!.y);
    expect(box.height).toBeLessThan(60);
    await page.screenshot({ path: "e2e-out/cockpit_manual_line.png" });
    expect(errors).toEqual([]);
  });

  // review 7 Dec 2026: the line's label tooltip never shows on touch, so the confirm card says how it chose
  test("the line's BUY card says how the strike and the size were chosen", async ({ page }) => {
    const errors = await mock(page, { manual: "paper" });
    await page.goto("/index/NIFTY");
    const line = page.getByRole("region", { name: "Manual trade · NIFTY" });
    await line.getByRole("button", { name: "BUY NIFTY CE" }).click();
    // 10 Dec 2026: one line (strike, delta, lots, stop with its loss); how it chose folded under "Why this strike and size"
    await expect(line).toContainText("25,600 CE");
    await expect(line).toContainText("2 lots");
    await expect(line).toContainText("stop 25 % of premium");
    await expect(line).toContainText("How it was chosen: you pick CE or PE; the strike (delta ≈ 0.55, nearest expiry)");
    await expect(line.getByRole("button", { name: "BUY 2 lots 25600 CE" })).toBeVisible();
    expect(errors).toEqual([]);
  });

  // user 8 Dec 2026: "no need to ask for confirmation, it can still show the data and strike it selected .. one more
  // time click on the same BUY CE/PE should place the order"
  test("a second click on the same BUY places what the card shows; no confirm button; a double-click buys nothing", async ({ page }) => {
    const errors = await mock(page, { manual: "paper" });
    const buys: unknown[] = [];
    page.on("request", (r) => { if (r.method() === "POST" && r.url().endsWith("/manual/buy")) buys.push(r.postDataJSON()); });
    await page.goto("/index/NIFTY");
    const line = page.getByRole("region", { name: "Manual trade · NIFTY" });
    await line.getByRole("button", { name: "BUY NIFTY CE" }).click();
    const armed = line.getByRole("button", { name: "BUY 2 lots 25600 CE" });
    await expect(armed).toBeVisible();                                   // the button names the order it places
    await expect(line).toContainText("25,600 CE");
    await expect(line).toContainText("Click BUY 2 lots 25600 CE again to buy it");
    await expect(line.getByRole("button", { name: /Confirm/ })).toHaveCount(0);
    await expect(line.getByRole("button", { name: "Cancel" })).toHaveCount(0);
    await expect(line.getByRole("button", { name: "BUY NIFTY PE" })).toBeVisible();   // the other side is not armed
    await armed.click();                                                  // the double-click's second half: ignored
    expect(buys).toEqual([]);
    await page.waitForTimeout(600);
    await armed.click();
    await expect.poll(() => buys.length).toBe(1);
    expect(buys[0]).toEqual({ underlying: "NIFTY", side: "CE", symbol: "NIFTY 25600 CE 08 DEC 26", lots: 2, confirm: "BUY" });
    await expect(line.getByRole("button", { name: "BUY NIFTY CE" })).toBeVisible();   // the card closes after the buy
    await page.screenshot({ path: "e2e-out/cockpit_manual_second_click.png" });
    expect(errors).toEqual([]);
  });

  // user 10 Dec 2026 ("build 1, 2 and 6"): an index stop and target typed on the card re-price the buy with them; the
  // second click buys with those lines; the card says the stop, its loss and the R
  test("index lines typed on the card re-price the buy and go with it", async ({ page }) => {
    const errors = await mock(page, { manual: "paper" });
    const quotes: string[] = [], buys: unknown[] = [];
    await page.route("**/api/execution/accounts/5/manual/auto-quote**", (r) => {
      const u = new URL(r.request().url());
      quotes.push(u.search);
      const lines = u.searchParams.get("stop") != null;
      return r.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify(lines ? { ...QUOTE, lots: 3,
        quantity: 195, stopPct: 31.5, lossRoom: 9000, thetaPerHour: -420, plan: { mode: "INDEX", brokerStopPct: 31.5,
          indexStop: 25570, indexTarget: 25660, stopPoints: 29, targetPoints: 61, lossPerLot: 1100, loss: 3300,
          worstPerLot: 2600, worst: 7800, rewardPerLot: 2080, reward: 6240, rewardRisk: 1.89 } } : QUOTE) });
    });
    page.on("request", (r) => { if (r.method() === "POST" && r.url().endsWith("/manual/buy")) buys.push(r.postDataJSON()); });
    await page.goto("/index/NIFTY");
    const line = page.getByRole("region", { name: "Manual trade · NIFTY" });
    await line.getByRole("button", { name: "BUY NIFTY CE" }).click();
    await expect(line.getByRole("button", { name: "BUY 2 lots 25600 CE" })).toBeVisible();
    await line.getByLabel("Index stop").fill("25570");
    await line.getByLabel("Index target").fill("25660");
    await line.getByRole("button", { name: "Apply" }).click();
    await expect.poll(() => quotes.at(-1)).toContain("stop=25570");
    expect(quotes.at(-1)).toContain("target=25660");
    const armed = line.getByRole("button", { name: "BUY 3 lots 25600 CE" });
    await expect(armed).toBeVisible();
    await expect(line).toContainText("stop 25,570");
    await expect(line).toContainText("−₹3.3 K");
    await expect(line).toContainText("37 % of the loss room");
    await expect(line).toContainText("1.9 R");
    await expect(line).toContainText("broker stop 31.5 %");
    await line.screenshot({ path: "e2e-out/cockpit_manual_index_lines.png" });
    await page.waitForTimeout(600);
    await armed.click();
    await expect.poll(() => buys.length).toBe(1);
    expect(buys[0]).toEqual({ underlying: "NIFTY", side: "CE", symbol: "NIFTY 25600 CE 08 DEC 26", lots: 3, confirm: "BUY",
      stop: 25570, target: 25660 });
    expect(errors).toEqual([]);
  });

  // user 10 Dec 2026: "Manual trading should allow me to enter or select number of lots"
  test("lots typed in the Lots box are quoted and bought as the trader's own; a change re-prices an open card", async ({ page }) => {
    const errors = await mock(page, { manual: "paper" });
    const quotes: string[] = [], buys: unknown[] = [];
    await page.route("**/api/execution/accounts/5/manual/auto-quote**", (r) => {
      const u = new URL(r.request().url());
      quotes.push(u.search);
      const own = u.searchParams.get("lots");
      const n = own ? Math.min(Number(own), 40) : 2;           // the account's capital pays for 40 lots
      return r.fulfill({ status: 200, contentType: "application/json", body: JSON.stringify({ ...QUOTE, lots: n,
        quantity: 65 * n, autoLots: 2, ownLots: own != null, maxLots: 40,
        warnings: n > 2 ? [`${n} lot(s) lose about Rs ${(1950 * n).toLocaleString("en-IN")} at the broker stop: over the Rs 4,000 (2.0 % of the capital) that the automatic size of 2 lot(s) keeps to`] : [] }) });
    });
    page.on("request", (r) => { if (r.method() === "POST" && r.url().endsWith("/manual/buy")) buys.push(r.postDataJSON()); });
    await page.goto("/index/NIFTY");
    const line = page.getByRole("region", { name: "Manual trade · NIFTY" });
    const lots = line.getByLabel("Lots");
    await expect(lots).toHaveAttribute("placeholder", "auto");
    await lots.fill("4");
    await line.getByRole("button", { name: "BUY NIFTY CE" }).click();
    await expect.poll(() => quotes.at(-1)).toContain("lots=4");
    await expect(line.getByRole("button", { name: "BUY 4 lots 25600 CE" })).toBeVisible();
    await expect(line).toContainText("(yours; auto 2; capital pays for 40)");
    await expect(line).toContainText("over the Rs 4,000");
    // a change while the card is open: the button is not armed with the old size, a fresh quote arms the new one
    await lots.fill("3");
    await expect(line.getByRole("button", { name: "BUY 4 lots 25600 CE" })).toHaveCount(0);
    await expect.poll(() => quotes.at(-1)).toContain("lots=3");
    const armed = line.getByRole("button", { name: "BUY 3 lots 25600 CE" });
    await expect(armed).toBeVisible();
    await line.screenshot({ path: "e2e-out/cockpit_manual_own_lots.png" });
    await page.waitForTimeout(600);
    await armed.click();
    await expect.poll(() => buys.length).toBe(1);
    expect(buys[0]).toEqual({ underlying: "NIFTY", side: "CE", symbol: "NIFTY 25600 CE 08 DEC 26", lots: 3, ownLots: true,
      confirm: "BUY" });
    // not a size: the buttons say why and buy nothing
    await lots.fill("0");
    await expect(line.getByRole("button", { name: "BUY NIFTY CE" })).toBeDisabled();
    await expect(line).toContainText("lots: a whole number, 1 or more");
    // user 10 Dec 2026: no fixed 10; more than the capital pays for is quoted at what it pays for
    await lots.fill("60");
    await line.getByRole("button", { name: "BUY NIFTY CE" }).click();
    await expect.poll(() => quotes.at(-1)).toContain("lots=60");
    await expect(line.getByRole("button", { name: "BUY 40 lots 25600 CE" })).toBeVisible();
    // empty again: the automatic size, no lots in the quote
    await lots.fill("");
    await line.getByRole("button", { name: "BUY NIFTY PE" }).click();
    await expect.poll(() => quotes.length).toBeGreaterThanOrEqual(3);
    expect(quotes.at(-1)).not.toContain("lots=");
    expect(errors).toEqual([]);
  });

  test("a refused buy disarms the button: the next click shows a fresh price and never re-sends the refused buy", async ({ page }) => {
    const errors = await mock(page, { manual: "paper" });
    let buys = 0, quotes = 0;
    await page.route("**/api/execution/accounts/5/manual/buy", (r) => { buys++; return r.fulfill({ status: 409, contentType: "application/json",
      body: JSON.stringify({ message: "the best contract is now NIFTY 25650 CE 08 DEC 26 (you confirmed NIFTY 25600 CE 08 DEC 26)" }) }); });
    page.on("request", (r) => { if (r.url().includes("/manual/auto-quote")) quotes++; });
    await page.goto("/index/NIFTY");
    const line = page.getByRole("region", { name: "Manual trade · NIFTY" });
    await line.getByRole("button", { name: "BUY NIFTY CE" }).click();
    await page.waitForTimeout(600);
    await line.getByRole("button", { name: "BUY 2 lots 25600 CE" }).click();
    await expect(line).toContainText("Not bought:");
    await expect(line).toContainText("the best contract is now NIFTY 25650 CE");
    const plain = line.getByRole("button", { name: "BUY NIFTY CE" });
    await expect(plain).toBeVisible();                                    // disarmed: no card, no armed label
    expect(buys).toBe(1);
    const before = quotes;
    await plain.click();
    await expect.poll(() => quotes).toBe(before + 1);                     // a fresh price, not the refused buy again
    await expect(line.getByRole("button", { name: "BUY 2 lots 25600 CE" })).toBeVisible();
    expect(buys).toBe(1);
    expect(errors.filter((e) => !e.includes("409"))).toEqual([]);
  });

  test("an armed BUY goes back to plain after 30 s: its click then shows a fresh price, never buys the old one", async ({ page }) => {
    await page.clock.install();
    const errors = await mock(page, { manual: "paper" });
    let buys = 0;
    page.on("request", (r) => { if (r.method() === "POST" && r.url().endsWith("/manual/buy")) buys++; });
    await page.goto("/index/NIFTY");
    const line = page.getByRole("region", { name: "Manual trade · NIFTY" });
    await line.getByRole("button", { name: "BUY NIFTY CE" }).click();
    await expect(line.getByRole("button", { name: "BUY 2 lots 25600 CE" })).toBeVisible();
    await page.clock.runFor(31_000);
    await expect(line.getByRole("button", { name: "BUY NIFTY CE" })).toBeVisible();
    await expect(line).toContainText("The price shown expired after 30 s: nothing was bought");
    await line.getByRole("button", { name: "BUY NIFTY CE" }).click();
    await expect(line.getByRole("button", { name: "BUY 2 lots 25600 CE" })).toBeVisible();
    expect(buys).toBe(0);
    expect(errors).toEqual([]);
  });

  test("a held Enter key never turns the first click into a buy", async ({ page }) => {
    const errors = await mock(page, { manual: "paper" });
    let buys = 0;
    page.on("request", (r) => { if (r.method() === "POST" && r.url().endsWith("/manual/buy")) buys++; });
    await page.goto("/index/NIFTY");
    const line = page.getByRole("region", { name: "Manual trade · NIFTY" });
    await line.getByRole("button", { name: "BUY NIFTY CE" }).focus();
    await page.keyboard.down("Enter");                                    // held: the first press shows the price
    const armed = line.getByRole("button", { name: "BUY 2 lots 25600 CE" });
    await expect(armed).toBeVisible();
    await armed.focus();
    await page.waitForTimeout(600);
    await page.keyboard.down("Enter");                                    // still held: a real repeat keydown
    await page.waitForTimeout(300);
    await page.keyboard.up("Enter");
    expect(buys).toBe(0);
    await page.keyboard.press("Enter");                                   // a fresh press is the second click
    await expect.poll(() => buys).toBe(1);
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
    await expect(tape).toContainText("GEX+0.08obc PE off");           // obc-v31 would skip a PE burst now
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
    await expect(page.getByRole("complementary", { name: "NIFTY: position" })).toContainText("Position");
    await expect(page.getByRole("main")).toContainText("Strategies on NIFTY");
    const h = await heads(page);
    const at = (t: string) => h.findIndex((x) => x.startsWith(t));
    expect(at("Day context")).toBe(0);
    expect(at("Day context")).toBeLessThan(at("NIFTY · futures surges"));
    expect(at("Position")).toBeGreaterThan(at("NIFTY · futures surges"));
    // the position after the OI tape and ladder (user 7 Dec 2026: "Position - after the OI ladder")
    expect(at("Position")).toBeGreaterThan(at("NIFTY · OI tape"));
    expect(at("Strategies on NIFTY")).toBeGreaterThan(at("Position"));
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
  const errors = await mock(page, { manual: true });
  await page.goto("/index/NIFTY");
  await expect(page.getByRole("region", { name: "NIFTY now" })).toContainText("25,599.25");
  const chart = page.locator('svg[aria-roledescription="chart"]');
  const side = page.getByRole("complementary", { name: "NIFTY: position" });
  await expect(side).toBeVisible();
  expect((await side.boundingBox())!.y).toBeGreaterThan((await chart.boundingBox())!.y);
  const width = page.viewportSize()!.width;
  // the cockpit's own parts (the chart-order desk's Account select is known to be wider: not part of this change)
  // every element of the tape and the side column inside the phone's width (not only their outer boxes)
  const outside = await page.evaluate((w) => [...document.querySelectorAll<HTMLElement>('section[aria-label="NIFTY now"] *, aside *, [data-manual-line] *, [aria-label="Day context · NIFTY"] *, section[aria-label="NIFTY: market read and PCR"] *')]
    .filter((e) => e.getBoundingClientRect().width > 0 && e.getBoundingClientRect().right > w + 1)
    .filter((e) => ![...document.querySelectorAll<HTMLElement>("*")].some((p) => p !== e && p.contains(e)
      && getComputedStyle(p).overflowX !== "visible" && p.getBoundingClientRect().right <= w + 1))
    .slice(0, 5).map((e) => `${e.tagName.toLowerCase()} "${(e.textContent ?? "").slice(0, 30)}" right=${Math.round(e.getBoundingClientRect().right)}`), width);
  expect(outside).toEqual([]);
  // the manual line wraps on a phone, inside its width, still above the chart
  const manual = page.getByRole("region", { name: "Manual trade · NIFTY" });
  await expect(manual.getByRole("button", { name: "BUY NIFTY PE" })).toBeVisible();
  expect((await manual.boundingBox())!.y).toBeLessThan((await chart.boundingBox())!.y);
  // review 7 Dec 2026: two rows at most (three pushed the chart down): the badge and the buttons, then account and reason
  expect((await manual.boundingBox())!.height).toBeLessThan(90);
  const row = async (name: string) => Math.round((await manual.getByRole("button", { name }).boundingBox())!.y);
  expect(await row("BUY NIFTY CE")).toBe(await row("EXIT NIFTY"));
  await expect(manual.getByText("LIVE", { exact: true })).toBeVisible();          // the short badge, LIVE only
  await manual.screenshot({ path: "e2e-out/cockpit_manual_line_phone.png" });
  const sideBox = (await side.boundingBox())!;
  expect(sideBox.x + sideBox.width).toBeLessThanOrEqual(width + 1);
  await page.screenshot({ path: "e2e-out/cockpit_phone.png", fullPage: true });
  expect(errors).toEqual([]);
});

test("phone: an armed BUY's longer label stays inside the phone, on the buttons' row", async ({ page }, info) => {
  test.skip(info.project.name !== "small-375", "one phone is enough");
  const errors = await mock(page, { manual: "paper" });
  await page.goto("/index/NIFTY");
  const manual = page.getByRole("region", { name: "Manual trade · NIFTY" });
  await manual.getByRole("button", { name: "BUY NIFTY CE" }).click();
  const armed = manual.getByRole("button", { name: "BUY 2 lots 25600 CE" });
  await expect(armed).toBeVisible();
  const width = page.viewportSize()!.width;
  for (const name of ["BUY 2 lots 25600 CE", "BUY NIFTY PE", "EXIT NIFTY"]) {
    const box = (await manual.getByRole("button", { name }).boundingBox())!;
    expect(box.x + box.width, name).toBeLessThanOrEqual(width + 1);
  }
  const y = async (name: string) => Math.round((await manual.getByRole("button", { name }).boundingBox())!.y);
  expect(await y("BUY 2 lots 25600 CE")).toBe(await y("EXIT NIFTY"));
  await manual.screenshot({ path: "e2e-out/cockpit_manual_armed_phone.png" });
  expect(errors).toEqual([]);
});
