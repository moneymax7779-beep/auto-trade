import { expect, type Page, test } from "@playwright/test";

// The OI tape and strike ladder as floating windows over the expanded chart (3 Dec 2026). An earlier NIFTY day from
// stored answers only: nothing reaches a server or a broker.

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
const rect = (page: Page, id: string) => page.locator(`[data-float=${id}]`).boundingBox();
const expand = async (page: Page) => {
  await page.locator('button[title^="full screen"]').click();
  await expect(page.locator("[data-chart].fixed")).toBeVisible();
};

test.describe("desktop", () => {
  test.use({ viewport: { width: 1600, height: 900 }, isMobile: false, hasTouch: false });
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });

  test("two windows float over the expanded chart only, and move, clamp, fade, fold, close and persist", async ({ page }) => {
    const errors = await mock(page);
    await page.goto("/index/NIFTY");
    await expect(page.locator('svg[aria-roledescription="chart"]')).toBeVisible();
    await expect(page.locator("[data-float]")).toHaveCount(0);                // the page's own layout: no windows
    await expect(page.getByRole("group", { name: "Floating windows" })).toHaveCount(0);

    await expand(page);
    const tape = page.locator("[data-float=oi-tape]"), ladder = page.locator("[data-float=oi-strikes]");
    await expect(tape).toBeVisible();
    await expect(ladder).toBeVisible();
    await expect(tape.locator(".overflow-auto")).toHaveCSS("opacity", "0.8");
    // the ladder is ATM ± 7 strikes and nothing else (25,300 .. 26,000 around ATM 25,650)
    const band = ladder.getByRole("group", { name: /strikes at .* ATM ± 7/ });
    await expect(band).toContainText("25,300");
    await expect(band).toContainText("26,000");
    await expect(band).not.toContainText("25,250");
    await expect(band).not.toContainText("26,050");
    await expect(ladder.locator(".overflow-auto button")).toHaveCount(0);

    // drag the tape by its bar; the place is stored once let go
    const t0 = (await rect(page, "oi-tape"))!;
    await page.mouse.move(t0.x + 200, t0.y + 15);
    await page.mouse.down();
    await page.mouse.move(t0.x + 100, t0.y + 215, { steps: 5 });
    await page.mouse.up();
    const t1 = (await rect(page, "oi-tape"))!;
    expect(Math.round(t1.x - t0.x)).toBe(-100);
    expect(Math.round(t1.y - t0.y)).toBe(200);

    // dragged far off the top-left: it stays below the toolbar with 120 px of its bar on screen
    await page.mouse.move(t1.x + 200, t1.y + 15);
    await page.mouse.down();
    await page.mouse.move(-2000, -2000, { steps: 4 });
    await page.mouse.up();
    const t2 = (await rect(page, "oi-tape"))!;
    const toolbar = (await page.locator("[data-float-top]").boundingBox())!;
    expect(t2.x + t2.width).toBeGreaterThanOrEqual(119);
    expect(t2.y).toBeGreaterThanOrEqual(Math.floor(toolbar.y + toolbar.height));
    await expect(page.getByRole("button", { name: "✕ Close" })).toBeVisible();

    // keyboard: the handle moves it 10 px, Shift 50 px
    await page.getByRole("button", { name: /^Move NIFTY · OI tape/ }).focus();
    await page.keyboard.press("Shift+ArrowRight");
    await page.keyboard.press("ArrowDown");
    const t3 = (await rect(page, "oi-tape"))!;
    expect(Math.round(t3.x - t2.x)).toBe(50);
    expect(Math.round(t3.y - t2.y)).toBe(10);

    // opacity: the content fades, the bar stays readable
    await page.getByRole("button", { name: "More see-through: NIFTY · OI tape" }).click();
    await page.getByRole("button", { name: "More see-through: NIFTY · OI tape" }).click();
    await expect(tape.locator(".overflow-auto")).toHaveCSS("opacity", "0.6");
    await expect(tape.locator(":scope > div").first()).toHaveCSS("opacity", "0.8");

    // fold, close, reopen from the toolbar
    await page.getByRole("button", { name: "Fold NIFTY · strikes" }).click();
    expect((await rect(page, "oi-strikes"))!.height).toBeLessThan(40);
    await page.getByRole("button", { name: "Close NIFTY · strikes" }).click();
    await expect(ladder).toHaveCount(0);
    const tools = page.getByRole("group", { name: "Floating windows" });
    await tools.getByRole("button", { name: "strikes" }).click();
    await expect(ladder).toBeVisible();

    // no session: the line orders stay in the toolbar, greyed, with the reason (no manual accounts in this mock: no buy)
    const lines = tools.getByRole("button", { name: "lines" });
    await expect(lines).toHaveAttribute("aria-disabled", "true");
    await expect(lines).toHaveAccessibleDescription("(live session only)");
    await expect(tools.getByText("(live session only)")).toBeVisible();
    await expect(tools.getByRole("button", { name: "buy" })).toHaveCount(0);
    await lines.click({ force: true });   // aria-disabled: Playwright would wait for it to enable
    await expect(page.locator("[data-float=chart-orders]")).toHaveCount(0);

    // kept across a reload
    await page.reload();
    await expand(page);
    const t4 = (await rect(page, "oi-tape"))!;
    expect(Math.round(t4.x)).toBe(Math.round(t3.x));
    expect(Math.round(t4.y)).toBe(Math.round(t3.y));
    await expect(tape.locator(".overflow-auto")).toHaveCSS("opacity", "0.6");

    // reset windows: default place and opacity
    await page.getByRole("button", { name: "reset windows" }).click();
    expect(Math.round((await rect(page, "oi-tape"))!.x)).toBe(Math.round(1600 * 0.19));
    await expect(tape.locator(".overflow-auto")).toHaveCSS("opacity", "0.8");

    // a wheel over a window scrolls the window, not the chart
    const t5 = (await rect(page, "oi-tape"))!;
    await page.mouse.move(t5.x + 200, t5.y + 150);
    await page.mouse.wheel(0, 400);
    await expect(page.locator("[data-chart] button", { hasText: /^reset$/ })).toHaveClass(/invisible/);
    expect(errors).toEqual([]);
  });
});

test("a phone's expanded chart has no floating windows", async ({ page }, info) => {
  test.skip(info.project.name !== "small-375", "one phone width is enough");
  const errors = await mock(page);
  await page.goto("/index/NIFTY");
  await expand(page);
  await expect(page.locator("[data-float]")).toHaveCount(0);
  await expect(page.getByRole("group", { name: "Floating windows" })).toHaveCount(0);
  expect(errors).toEqual([]);
});

// A live PAPER day with five line trades (two finished, one open, two waiting) and one PAPER manual account.
const order = (id: number, side: "CE" | "PE", status: string, entry: number, stop: number, target: number, from: string, to: string | null) => ({
  id, underlying: "NIFTY", side, kind: "BREAKOUT", entry, stop, target, buffer: 2, noChase: 8, lots: 1, validUntil: "14:45:00", status,
  reason: null, version: 1, symbol: status === "ARMED" ? null : "NIFTY 25500 CE 08 DEC 26",
  events: [{ at: from, kind: "ARMED", actor: "owner", index: entry, detail: "{}" }, ...(to ? [{ at: to, kind: status, actor: "engine", index: entry, detail: "{}" }] : [])],
  position: status === "CLOSED" ? { open: 0, entry: 100, status: "CLOSED", exit_reason: "TARGET", gross: 4000, charges: 100 }
    : status === "OPEN" ? { open: 65, entry: 110, status: "OPEN", exit_reason: null, gross: null, charges: null } : undefined,
});
const ORDERS = [order(1, "PE", "CLOSED", 25700, 25730, 25640, "09:40:00", "10:10:00"), order(2, "CE", "CLOSED", 25560, 25530, 25620, "10:40:00", "11:00:00"),
  order(3, "PE", "OPEN", 25520, 25550, 25460, "13:00:00", null), order(4, "CE", "ARMED", 25560, 25530, 25620, "13:30:00", null),
  order(5, "PE", "ARMED", 25440, 25470, 25380, "14:00:00", null)];
const MANUAL = { id: 5, name: "PAPER-40", broker: "PAPER", mode: "PAPER", liveSwitch: false, canBuy: true, canExit: true, liveBlocked: null, blocked: null, lots: 1, open: [] };

async function mockLive(page: Page) {
  const errors = await mock(page);
  const json = (body: unknown) => ({ status: 200, contentType: "application/json", body: JSON.stringify(body) });
  // registered after mock(): Playwright tries the newest route first, so these answers win
  await page.route("**/api/**", async (route) => {
    const p = new URL(route.request().url()).pathname;
    if (p === "/api/status") {
      return route.fulfill(json({ session: 1292, status: "RUNNING", mode: "PAPER", date: DAY, killSwitches: [], openPositions: [], closedPositions: [],
        strategy: { "NIFTY · chart-line": { time: "15:29", spot: 25470, CE: "IDLE", PE: "IDLE", state: { direction: 0, participation: 0, structure: 0, continuation: 0, regime: "RANGE", label: "range" } } } }));
    }
    if (p === "/api/chart-lines/chart-orders") return route.fulfill(json({ account: "Live set", mode: "PAPER", canArm: true, canExit: true, engine: { running: true, lastSeen: null }, orders: ORDERS }));
    if (p === "/api/chart-lines/manual/quote") return route.fulfill(json({ symbol: "NIFTY 25500 CE 08 DEC 26", lotSize: 65, ask: 120, bid: 119, spot: 25470 }));
    if (p === "/api/chart-lines/preview") return route.fulfill(json({ targets: [] }));
    if (p === "/api/execution/manual/accounts") return route.fulfill(json([MANUAL]));
    if (p === "/api/execution/accounts/5/manual") return route.fulfill(json({ ...MANUAL, killSwitch: null, orders: [] }));
    return route.fallback();
  });
  return errors;
}
const lineFill = (page: Page, label: RegExp) => page.locator('svg[aria-roledescription="chart"] text').filter({ hasText: label }).first().getAttribute("fill");

test.describe("desktop, live day", () => {
  test.use({ viewport: { width: 1600, height: 900 }, isMobile: false, hasTouch: false });
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });

  test("line orders and manual buy float too; each line trade has its own colour; the page behind is inert", async ({ page }) => {
    const errors = await mockLive(page);
    await page.goto("/index/NIFTY");
    await expand(page);
    const tools = page.getByRole("group", { name: "Floating windows" });
    await expect(tools.getByRole("button")).toHaveText(["OI tape", "strikes", "lines", "buy", "reset windows"]);
    const lines = page.locator("[data-float=chart-orders]"), buy = page.locator("[data-float=manual-buy]");
    await expect(lines.getByRole("button", { name: "Draw Buy CE" })).toBeVisible();
    await expect(lines.getByRole("button", { name: "Exit now" })).toBeVisible();          // the open trade #3
    await expect(buy.getByRole("button", { name: /BUY NIFTY CE/ })).toBeVisible();
    // review 7 Dec 2026: the floating buy window is the only manual buy while expanded (the page's line steps aside, so no
    // second confirm stays open behind the modal chart); it comes back on Close
    await expect(page.locator("[data-manual-line]")).toHaveCount(0);

    // the day's trades take the palette in turn; the three working together never share a colour
    expect(await lineFill(page, /^#3 PE entered/)).toBe("#c026d3");
    expect(await lineFill(page, /^#3 PE stop/)).toBe("#c026d3");
    expect(await lineFill(page, /^#4 CE entry/)).toBe("#a16207");
    expect(await lineFill(page, /^#5 PE entry/)).toBe("#2563eb");

    // a new line from the floating desk: its draft is drawn in the colour it will keep once armed (the next free one)
    await lines.getByRole("button", { name: "Draw Buy CE" }).click();
    const svg = (await page.locator('svg[aria-roledescription="chart"]').boundingBox())!;
    await page.mouse.click(svg.x + 160, svg.y + 200);
    await expect(lines.getByRole("button", { name: "Arm" })).toBeVisible();
    expect(await lineFill(page, /^new CE entry/)).toBe("#ea580c");

    // modal: nothing outside the expanded chart can take focus (the page's own Arm and Buy are under it)
    const outside = await page.evaluate(() => [...document.querySelectorAll<HTMLElement>("button, input, select, a[href], [tabindex]")]
      .filter((e) => e.tabIndex >= 0 && !e.closest("[inert]") && e.offsetParent !== null && !e.closest("[data-chart][role=dialog]")).length);
    expect(outside).toBe(0);
    await page.getByRole("button", { name: "✕ Close" }).click();
    expect(await page.locator("[inert]").count()).toBe(0);
    await expect(page.locator("[data-manual-line]")).toHaveCount(1);
    expect(errors).toEqual([]);
  });
});
