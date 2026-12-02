import { expect, type Locator, type Page, test } from "@playwright/test";
import { ACCOUNTS } from "./mocks";

// The index chart's pro controls (30 Nov 2026, user: "current chart is not flexible enough to zoom in zoom out, move left,
// move right, I want a professional chart"): wheel / pinch zoom, pan with a glide, keys, per-axis double-click, the
// candles' timeframes and the legend; above all, that none of it moves a chart order's line, and that a deliberate drag of
// one still sends exactly one move. Stored API answers only: nothing reaches a server or a broker.

const DAY = "2026-11-30";
const OPEN = 9 * 60 + 15;
const hhmm = (m: number) => `${String(Math.floor(m / 60)).padStart(2, "0")}:${String(m % 60).padStart(2, "0")}`;
const price = (i: number) => Math.round((26_000 + 18 * Math.sin(i / 14) + 0.08 * i) * 20) / 20;

/** The day's minutes from 09:15 to {@code last} (inclusive): closes, minute bars, 3-minute candles, futures volume. */
function day(last: number) {
  const n = last - OPEN + 1;
  const index: [string, number][] = [], minutes: [string, number, number, number, number][] = [], volume: [string, number, number][] = [];
  for (let i = 0; i < n; i++) {
    const t = hhmm(OPEN + i), c = price(i), o = i ? price(i - 1) : c;
    index.push([t, c]);
    minutes.push([t, o, Math.max(o, c) + 1.5, Math.min(o, c) - 1.5, c]);
    volume.push([t, 1_000 + (i % 7) * 150, 1_000]);
  }
  const candles: [string, number, number, number, number][] = [];
  for (let i = 0; i + 3 <= n; i += 3) {
    const k = minutes.slice(i, i + 3);
    candles.push([k[0][0], k[0][1], Math.max(...k.map((b) => b[2])), Math.min(...k.map((b) => b[3])), k[2][4]]);
  }
  return { index, minutes, volume, candles };
}

interface State { posts: { url: string; body: Record<string, unknown> }[]; last: number; mode: string; lastEvent?: string;
  orders: unknown[]; step: number;
  /** uncaught errors on the page (each test ends with none) */
  errors: string[] }

const ORDER = { id: 42, underlying: "NIFTY", side: "CE", kind: "BREAKOUT", entry: 26_030, stop: 26_000, target: 26_090, buffer: 2,
  noChase: 8, lots: 1, validUntil: "14:45", status: "ARMED", reason: null, version: 3, symbol: null, mode: "PAPER",
  events: [{ at: "10:05:00", kind: "ARMED", actor: "owner", index: 26_010, detail: "" }] };

async function mock(page: Page, init: Partial<State> = {}): Promise<State> {
  const s: State = { posts: [], last: 11 * 60 + 30, mode: "PAPER", orders: [ORDER], step: 0, errors: [], ...init };
  page.on("pageerror", (e) => s.errors.push(e.message));
  const json = (body: unknown, status = 200) => ({ status, contentType: "application/json", body: JSON.stringify(body) });
  await page.addInitScript(() => { try { localStorage.setItem("chart-desk-account", "5"); } catch { /* none */ } });
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const url = new URL(req.url());
    const p = url.pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (req.method() === "POST") {
      const body = req.postDataJSON() as Record<string, unknown>;
      s.posts.push({ url: p, body });
      return route.fulfill(json({ ...ORDER, ...body, version: 4 }));
    }
    const d = day(s.last);
    if (p === "/api/me") return route.fulfill(json({ mode: "none", user: "local-owner", operator: true, logout: false }));
    if (p === "/api/execution/me") return route.fulfill(json({ user: "owner", admin: true, tenants: [{ id: 1, name: "Owner", role: "OWNER", mayAct: true, manages: true, canStop: true }] }));
    if (p === "/api/execution/accounts") return route.fulfill(json(ACCOUNTS));
    if (p === "/api/status") {
      return route.fulfill(json({ session: 501, status: "RUNNING", mode: s.mode, date: DAY, strategy: {}, openPositions: [],
        closedPositions: [], killSwitches: [], lastEvent: s.lastEvent ?? null }));
    }
    if (p === "/api/sessions" || p === "/api/oi-tape/days") return route.fulfill(json([]));
    if (p === "/api/alerts") return route.fulfill(json({ active: [] }));
    if (p === "/api/surges") {
      s.step++;
      return route.fulfill(json({ date: DAY, underlyings: [{ underlying: "NIFTY", index: d.index, volume: d.volume, surges: [],
        historyAvailable: true, futuresExpiry: "2026-12-29", optionsExpiry: "2026-12-01" }] }));
    }
    if (p === "/api/structure" || /^\/api\/sessions\/\d+\/structure$/.test(p)) {
      return route.fulfill(json({ source: "ticks", candles: d.candles, minutes: d.minutes, ema9: [], ema20: [], swings: [], trades: [] }));
    }
    if (p === "/api/execution/manual/accounts") {
      return route.fulfill(json([{ id: 5, name: "PAPER-40", broker: "PAPER", mode: "PAPER", canBuy: true, canExit: true }]));
    }
    if (p === "/api/chart-lines/chart-orders") return route.fulfill(json({ account: "Live set", mode: "PAPER", canArm: false, canExit: false, orders: [] }));
    if (p === "/api/execution/accounts/5/chart-orders" || p === "/api/replay/chart-orders") {
      return route.fulfill(json({ account: "PAPER-40", mode: "PAPER", canArm: true, canExit: true, orders: s.orders,
        engine: { running: true, lastSeen: null } }));
    }
    return route.fulfill(json({ message: "not mocked" }, 404));
  });
  return s;
}

const chart = (page: Page) => page.locator('svg[aria-roledescription="chart"]');
/** The chart in the middle of the window (mouse coordinates outside the window reach nothing). */
const centre = async (page: Page) => {
  await expect(chart(page)).toBeVisible();
  await chart(page).evaluate((el) => el.scrollIntoView({ block: "center" }));
};
/** The time axis' labels, first..last (count). */
const ticks = (svg: Locator) => svg.evaluate((el) => {
  const t = [...el.querySelectorAll('text[font-size="11"]')].map((x) => x.textContent ?? "").filter((x) => /^\d\d:\d\d$/.test(x));
  return `${t[0]}..${t[t.length - 1]}`;
});
/** The chart order lines' labels on the price pane, e.g. "#42 CE stop 26,000.0". */
const lineLabels = (svg: Locator) => svg.evaluate((el) =>
  [...el.querySelectorAll("text")].map((x) => x.textContent ?? "").filter((x) => /^#42 CE|^(new CE entry|stop|target) /.test(x)).sort());
const moves = (s: State) => s.posts.filter((x) => x.url.endsWith("/move"));
/** The centre of a draggable line's touch strip. */
async function lineAt(page: Page, key: string) {
  const box = (await page.locator(`rect[data-line="${key}"]`).boundingBox())!;
  return { x: box.x + box.width * 0.45, y: box.y + box.height / 2 };
}
/** A point in the volume pane (a pan there never touches the price pane's lines). */
async function volumeSpot(svg: Locator, fx = 0.5) {
  const b = (await svg.boundingBox())!;
  return { x: b.x + b.width * fx, y: b.y + b.height - 40 };
}
/** The price axis' grid labels (they change when the axis rescales or moves). */
const priceLabels = (svg: Locator) => svg.evaluate((el) =>
  [...el.querySelectorAll("text[text-anchor=end]")].filter((x) => Number(x.getAttribute("x")) < 70).map((x) => x.textContent).join(","));
/** Pointer events as a touch screen sends them, in fractions of the chart's box (or at a page point with abs). */
const touch = (svg: Locator, list: [string, number, number, number][]) => svg.evaluate((el, items) => {
  const r = el.getBoundingClientRect();
  for (const [type, id, fx, fy] of items) {
    el.dispatchEvent(new PointerEvent(type, { bubbles: true, cancelable: true, pointerId: id, pointerType: "touch", isPrimary: id === 1,
      button: 0, buttons: type === "pointerup" ? 0 : 1, clientX: fx > 1 ? fx : r.x + r.width * fx, clientY: fy > 1 ? fy : r.y + r.height * fy }));
  }
}, list);
const frames = (page: Page) => page.evaluate(() => new Promise((r) => requestAnimationFrame(() => requestAnimationFrame(() => setTimeout(r, 50)))));

test.describe("desktop", () => {
  test.use({ viewport: { width: 1280, height: 900 }, isMobile: false, hasTouch: false });
  // one browser is enough for the desktop checks
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });

  test("wheel, keys, pans, glide and double-clicks never move a chart order's line", async ({ page }) => {
    const s = await mock(page);
    await page.goto("/index/NIFTY");
    const svg = chart(page);
    await expect(page.locator('rect[data-line="o:42:stop"]')).toHaveCount(1);
    await centre(page);
    const labels = await lineLabels(svg);
    expect(labels).toContain("#42 CE stop 26,000.0");
    const t0 = await ticks(svg);

    // the wheel zooms about the pointer, with no key held (and the page does not scroll)
    const plot = await volumeSpot(svg, 0.4);
    const scrollY = await page.evaluate(() => window.scrollY);
    await page.mouse.move(plot.x, plot.y);
    await page.mouse.wheel(0, -400);
    await frames(page);
    const zoomed = await ticks(svg);
    expect(zoomed).not.toBe(t0);
    expect(await page.evaluate(() => window.scrollY)).toBe(scrollY);
    // over the lines themselves, and over the price axis (stretches prices)
    const stop = await lineAt(page, "o:42:stop");
    await page.mouse.move(stop.x, stop.y);
    await page.mouse.wheel(0, 300);
    await page.mouse.wheel(120, 0);                        // a sideways swipe pans
    const box = (await svg.boundingBox())!;
    await page.mouse.move(box.x + 15, stop.y);
    await page.mouse.wheel(0, 300);
    await frames(page);

    // keys
    await svg.focus();
    for (const k of ["+", "+", "ArrowLeft", "ArrowRight", "-", "Home", "End", "Shift+ArrowLeft"]) await page.keyboard.press(k);
    // a quick pan let go while moving: it glides on
    const v = await volumeSpot(svg, 0.6);
    await page.mouse.move(v.x, v.y);
    await page.mouse.down();
    for (let i = 1; i <= 6; i++) await page.mouse.move(v.x - 25 * i, v.y);
    await page.mouse.up();
    const atRelease = await ticks(svg);
    await page.waitForTimeout(600);
    expect(await ticks(svg)).not.toBe(atRelease);          // it glided on after the release
    // double-click the plot (resets), the time axis, the price axis, and a line (nothing)
    await page.mouse.dblclick(v.x, v.y);
    await page.mouse.dblclick(box.x + box.width / 2, box.y + box.height - 6);
    await page.mouse.dblclick(box.x + 15, stop.y);
    const s2 = await lineAt(page, "o:42:stop");
    await page.mouse.dblclick(s2.x, s2.y);
    await frames(page);

    expect(moves(s)).toEqual([]);
    expect(s.posts).toEqual([]);
    expect(await lineLabels(svg)).toEqual(labels);
    expect(s.errors).toEqual([]);
  });

  test("dragging a line sends exactly one move, and the wheel and keys wait while it is held", async ({ page }) => {
    const s = await mock(page);
    await page.goto("/index/NIFTY");
    const svg = chart(page);
    await expect(page.locator('rect[data-line="o:42:stop"]')).toHaveCount(1);
    await centre(page);
    const p = await lineAt(page, "o:42:stop");
    await page.mouse.move(p.x, p.y);
    await page.mouse.down();
    await page.mouse.move(p.x, p.y - 10, { steps: 3 });
    await page.mouse.move(p.x, p.y - 30, { steps: 5 });
    const held = await ticks(svg), axis = await priceLabels(svg);
    // the keys below reach the chart (it took focus on the press), so their doing nothing is the rule, not a miss
    expect(await svg.evaluate((el) => document.activeElement === el)).toBe(true);
    await page.mouse.wheel(0, -500);
    await page.mouse.move(p.x - 300, p.y - 30);           // over the price axis: a wheel there would stretch prices
    await page.mouse.wheel(0, 500);
    await page.mouse.move(p.x, p.y - 30);
    await page.keyboard.press("+");
    await page.keyboard.press("ArrowLeft");
    await frames(page);
    expect(await ticks(svg)).toBe(held);                   // nothing zoomed or panned under the held line
    expect(await priceLabels(svg)).toBe(axis);             // and the price axis held still
    await page.mouse.up();
    await expect.poll(() => moves(s).length).toBe(1);
    const sent = moves(s)[0];
    expect(sent.url).toBe("/api/execution/accounts/5/chart-orders/42/move");
    expect(Object.keys(sent.body).sort()).toEqual(["stop", "version"]);
    expect(sent.body.version).toBe(3);
    const moved = sent.body.stop as number;
    expect(moved).toBeGreaterThan(26_000);                 // dragged up
    expect(moved).toBeLessThan(26_030);
    expect(moved * 2).toBe(Math.round(moved * 2));         // to half a point
    await page.waitForTimeout(300);
    expect(moves(s).length).toBe(1);
  });

  test("a held line follows the pointer, not the page: a layout shift above the chart moves nothing", async ({ page }) => {
    // the same drag twice: plain, then with the page above the chart growing 40 px while the line is held (the legend
    // re-wrapping did this in review); both must send the same price
    const sent: number[] = [];
    for (const shift of [false, true]) {
      const s = await mock(page);
      await page.goto("/index/NIFTY");
      await expect(page.locator('rect[data-line="o:42:stop"]')).toHaveCount(1);
      await centre(page);
      await page.evaluate(() => window.scrollTo(0, window.scrollY));
      const p = await lineAt(page, "o:42:stop");
      await page.mouse.move(p.x, p.y);
      await page.mouse.down();
      await page.mouse.move(p.x, p.y - 12, { steps: 3 });
      if (shift) {
        await chart(page).evaluate((el) => {
          const spacer = document.createElement("div");
          spacer.style.height = "40px";
          el.closest("[data-chart]")!.prepend(spacer);
        });
      }
      await page.mouse.move(p.x, p.y - 30, { steps: 4 });
      await page.mouse.up();
      await expect.poll(() => moves(s).length).toBe(1);
      sent.push(moves(s)[0].body.stop as number);
      expect(s.errors).toEqual([]);
      await page.unrouteAll({ behavior: "ignoreErrors" });
    }
    expect(sent[0]).toBeGreaterThan(26_000);
    expect(sent[1]).toBe(sent[0]);
  });

  test("wheel steps still waiting for their frame are dropped when a line is grabbed", async ({ page }) => {
    const s = await mock(page);
    await page.goto("/index/NIFTY");
    const svg = chart(page);
    await expect(page.locator('rect[data-line="o:42:stop"]')).toHaveCount(1);
    await centre(page);
    const t0 = await ticks(svg), axis = await priceLabels(svg);
    const p = await lineAt(page, "o:42:stop");
    // in one task: a zoom step over the plot and a stretch over the price axis, then the line taken before any frame ran
    await svg.evaluate((el, at) => {
      const r = el.getBoundingClientRect();
      el.dispatchEvent(new WheelEvent("wheel", { bubbles: true, cancelable: true, deltaY: -300, clientX: r.x + r.width * 0.5, clientY: at.y }));
      el.dispatchEvent(new WheelEvent("wheel", { bubbles: true, cancelable: true, deltaY: 300, clientX: r.x + 10, clientY: at.y }));
      el.dispatchEvent(new PointerEvent("pointerdown", { bubbles: true, pointerId: 9, pointerType: "mouse", button: 0, buttons: 1, clientX: at.x, clientY: at.y }));
    }, p);
    await frames(page);
    expect(await ticks(svg)).toBe(t0);
    expect(await priceLabels(svg)).toBe(axis);
    await svg.evaluate((el, at) => el.dispatchEvent(new PointerEvent("pointerup", { bubbles: true, pointerId: 9, pointerType: "mouse",
      button: 0, buttons: 0, clientX: at.x, clientY: at.y })), p);
    await page.waitForTimeout(300);
    expect(s.posts).toEqual([]);                           // held and let go unmoved: nothing sent
    expect(s.errors).toEqual([]);
  });

  test("a third finger during a pinch never takes a line", async ({ page }) => {
    const s = await mock(page);
    await page.goto("/index/NIFTY");
    const svg = chart(page);
    await expect(page.locator('rect[data-line="o:42:stop"]')).toHaveCount(1);
    await centre(page);
    const p = await lineAt(page, "o:42:stop");
    await touch(svg, [["pointerdown", 1, 0.3, 0.85], ["pointerdown", 2, 0.7, 0.85], ["pointerdown", 3, p.x, p.y],
      ["pointermove", 3, p.x, p.y - 20], ["pointermove", 3, p.x, p.y - 40], ["pointerup", 3, p.x, p.y - 40],
      ["pointerup", 1, 0.3, 0.85], ["pointerup", 2, 0.7, 0.85]]);
    await page.waitForTimeout(300);
    expect(s.posts).toEqual([]);
    expect(s.errors).toEqual([]);
  });

  test("at the whole day a scroll down goes to the page; a scroll up zooms the chart", async ({ page }) => {
    const s = await mock(page);
    await page.goto("/index/NIFTY");
    const svg = chart(page);
    await expect(svg).toBeVisible();
    await page.evaluate(() => { document.body.style.paddingBottom = "3000px"; });   // room to scroll below the chart
    await centre(page);
    const t0 = await ticks(svg), y0 = await page.evaluate(() => window.scrollY);
    const v = await volumeSpot(svg, 0.5);
    await page.mouse.move(v.x, v.y);
    await page.mouse.wheel(0, 300);
    await expect.poll(() => page.evaluate(() => window.scrollY)).toBeGreaterThan(y0);
    expect(await ticks(svg)).toBe(t0);
    await centre(page);
    const y1 = await page.evaluate(() => window.scrollY), w = await volumeSpot(svg, 0.5);
    await page.mouse.move(w.x, w.y);
    await page.mouse.wheel(0, -300);
    await frames(page);
    expect(await ticks(svg)).not.toBe(t0);
    expect(await page.evaluate(() => window.scrollY)).toBe(y1);
    // zoomed in, a scroll down zooms back out instead of scrolling the page
    await page.mouse.wheel(0, 100);
    await frames(page);
    expect(await page.evaluate(() => window.scrollY)).toBe(y1);
    expect(s.errors).toEqual([]);
  });

  test("a glide stops when a preset or reset moves the window", async ({ page }) => {
    const s = await mock(page);
    await page.goto("/index/NIFTY");
    const svg = chart(page);
    await expect(svg).toBeVisible();
    await centre(page);
    const toolbar = page.getByRole("group", { name: "Time zoom" });
    for (const name of ["1h", "day"]) {
      await toolbar.getByRole("button", { name: "2h", exact: true }).click();
      await svg.focus();
      await page.keyboard.press("Home");                  // room to glide later in the day
      const v = await volumeSpot(svg, 0.7);
      await page.mouse.move(v.x, v.y);
      await page.mouse.down();
      for (let i = 1; i <= 6; i++) await page.mouse.move(v.x - 30 * i, v.y);
      await page.mouse.up();
      await toolbar.getByRole("button", { name, exact: true }).click();
      const after = await ticks(svg);
      await page.waitForTimeout(600);
      expect(await ticks(svg), name).toBe(after);
    }
    expect(s.errors).toEqual([]);
  });

  test("a sideways drag that starts on a line moves nothing", async ({ page }) => {
    const s = await mock(page);
    await page.goto("/index/NIFTY");
    await expect(page.locator('rect[data-line="o:42:entry"]')).toHaveCount(1);
    await centre(page);
    const p = await lineAt(page, "o:42:entry");
    await page.mouse.move(p.x, p.y);
    await page.mouse.down();
    await page.mouse.move(p.x - 120, p.y + 3, { steps: 8 });
    await page.mouse.up();
    await page.waitForTimeout(300);
    expect(s.posts).toEqual([]);
  });

  test("a drawn draft: placed by a click, its lines dragged, untouched by zoom and pan, nothing sent", async ({ page }) => {
    const s = await mock(page, { orders: [] });
    await page.goto("/index/NIFTY");
    const svg = chart(page);
    await expect(svg).toBeVisible();
    await page.getByRole("button", { name: "Draw Buy CE" }).click();
    await centre(page);
    const b = (await svg.boundingBox())!;
    await page.mouse.click(b.x + b.width * 0.5, b.y + b.height * 0.12);
    const entry = page.getByLabel("entry"), stopInput = page.getByLabel("stop"), target = page.getByLabel("target");
    await expect(entry).toBeVisible();
    const before = [await entry.inputValue(), await stopInput.inputValue(), await target.inputValue()];
    const v = await volumeSpot(svg, 0.5);
    await page.mouse.move(v.x, v.y);
    await page.mouse.wheel(0, -300);
    await page.mouse.down();
    await page.mouse.move(v.x - 150, v.y, { steps: 6 });
    await page.mouse.up();
    await svg.focus();
    await page.keyboard.press("-");
    await frames(page);
    expect([await entry.inputValue(), await stopInput.inputValue(), await target.inputValue()]).toEqual(before);
    await centre(page);
    const p = await lineAt(page, "draft:stop");
    await page.mouse.move(p.x, p.y);
    await page.mouse.down();
    await page.mouse.move(p.x, p.y + 25, { steps: 5 });
    await page.mouse.up();
    await expect.poll(async () => Number(await stopInput.inputValue())).toBeLessThan(Number(before[1]));
    expect(await entry.inputValue()).toBe(before[0]);
    expect(s.posts).toEqual([]);
  });

  test("timeframes, legend, zoom limit and 1-minute labels", async ({ page }) => {
    await mock(page);
    await page.goto("/index/NIFTY");
    const svg = chart(page);
    await expect(svg).toBeVisible();
    const group = page.getByRole("group", { name: "Candles" });
    const legend = page.getByTestId("chart-legend");
    await group.getByRole("button", { name: "1m", exact: true }).click();
    await expect(legend).toContainText("11:30");
    await expect(legend).toContainText("O 26,");
    await group.getByRole("button", { name: "5m", exact: true }).click();
    await expect(legend).toContainText("11:30–11:34 · 5m");
    await group.getByRole("button", { name: "3m", exact: true }).click();
    // 3 minutes are ma-cross's closed bars: the forming 11:30 one is not drawn yet, so the legend reads the minute
    await expect(legend).toContainText("11:30");
    await svg.focus();
    for (let i = 0; i < 30; i++) await page.keyboard.press("+");
    await expect.poll(() => ticks(svg)).toMatch(/^\d\d:\d\d\.\.\d\d:\d\d$/);
    const labels = await svg.evaluate((el) => [...el.querySelectorAll('text[font-size="11"]')].map((x) => x.textContent ?? "").filter((x) => /^\d\d:\d\d$/.test(x)));
    // zoomed in to the limit: about 15 minutes, labelled as densely as the chart's width allows (every minute from
    // ~830 px of plot; since the index cockpit's side column (2 Dec 2026) a 1280 px window gives every 2 minutes)
    const mins = labels.map((t) => Number(t.slice(0, 2)) * 60 + Number(t.slice(3)));
    const plotPx = (await svg.boundingBox())!.width * 0.84;
    expect(mins[1] - mins[0]).toBe(plotPx >= 780 ? 1 : 2);
    expect(labels.length).toBeGreaterThanOrEqual(plotPx >= 780 ? 14 : 7);
    expect(mins[mins.length - 1] - mins[0]).toBeLessThanOrEqual(16);
    // hovering a minute: the legend follows it, the time axis tags it
    await centre(page);
    const b = (await svg.boundingBox())!;
    await page.mouse.move(b.x + b.width * 0.3, b.y + b.height * 0.25);
    await expect(legend).not.toContainText("11:30");
    await page.screenshot({ path: "e2e-out/prochart_desktop_zoomed.png" });
  });

  test("the live refresh follows the latest minute at the edge and leaves a panned-back window alone", async ({ page }) => {
    await page.clock.install({ time: new Date("2026-11-30T11:31:00+05:30") });
    const s = await mock(page);
    await page.goto("/index/NIFTY");
    const svg = chart(page);
    await expect(svg).toBeVisible();
    await svg.focus();
    for (let i = 0; i < 8; i++) await page.keyboard.press("+");   // zoomed about the latest minute: it stays in view
    await page.keyboard.press("End");                     // the latest minute at the right edge
    const edge = await ticks(svg);
    s.last += 6;
    await page.clock.runFor(31_000);
    await expect.poll(() => ticks(svg)).not.toBe(edge);   // the window moved on with the new minutes
    await page.keyboard.press("Home");                    // panned back to the open
    const back = await ticks(svg);
    s.last += 6;
    await page.clock.runFor(31_000);
    await expect.poll(() => s.step).toBeGreaterThanOrEqual(3);
    await page.waitForTimeout(200);
    expect(await ticks(svg)).toBe(back);                  // not jumped
    await expect(page.getByRole("button", { name: "Go to the latest minute" })).toBeVisible();
    await page.getByRole("button", { name: "Go to the latest minute" }).click();
    expect(await ticks(svg)).not.toBe(back);
  });

  test("a replay's chart stops at its clock, candles too", async ({ page }) => {
    await mock(page, { mode: "PAPER_REPLAY", lastEvent: "10:00:30", orders: [] });
    await page.goto("/index/NIFTY");
    const svg = chart(page);
    await expect(svg).toBeVisible();
    const group = page.getByRole("group", { name: "Candles" });
    const legend = page.getByTestId("chart-legend");
    await group.getByRole("button", { name: "1m", exact: true }).click();
    await expect(legend).toContainText("09:59");
    await group.getByRole("button", { name: "3m", exact: true }).click();
    await expect(legend).toContainText("09:57–09:59 · 3m");
    await group.getByRole("button", { name: "15m", exact: true }).click();
    await expect(legend).toContainText("09:45–09:59 · 15m");
  });
});

test("phone: two-finger pinch zooms, one finger pans, the page stays phone-wide", async ({ page }, info) => {
  test.skip(info.project.name !== "small-375", "one phone is enough");
  const s = await mock(page);
  await page.goto("/index/NIFTY");
  const svg = chart(page);
  await expect(svg).toBeVisible();
  await svg.scrollIntoViewIfNeeded();
  const t0 = await ticks(svg);
  // touch pointers as the browser sends them (touch-action pan-y leaves sideways and two-finger moves to the chart)
  await touch(svg, [["pointerdown", 1, 0.45, 0.3], ["pointerdown", 2, 0.55, 0.3],
    ["pointermove", 1, 0.35, 0.3], ["pointermove", 2, 0.65, 0.3], ["pointermove", 1, 0.25, 0.3], ["pointermove", 2, 0.75, 0.3],
    ["pointerup", 1, 0.25, 0.3], ["pointerup", 2, 0.75, 0.3]]);
  const pinched = await ticks(svg);
  expect(pinched).not.toBe(t0);
  await touch(svg, [["pointerdown", 3, 0.3, 0.85], ["pointermove", 3, 0.4, 0.85], ["pointermove", 3, 0.6, 0.85], ["pointerup", 3, 0.6, 0.85]]);
  await page.waitForTimeout(400);
  expect(await ticks(svg)).not.toBe(pinched);
  const width = page.viewportSize()!.width;
  // the chart and its toolbar fit the phone (the chart-order desk's Account select is wider on a phone: known, not the chart's)
  const wide = await svg.evaluate((el, w) => [...el.closest("[data-chart]")!.querySelectorAll<HTMLElement>("*")]
    .filter((e) => e.getBoundingClientRect().right > w + 0.5)
    .filter((e) => ![...document.querySelectorAll<HTMLElement>("*")].some((p) => p !== e && p.contains(e)
      && getComputedStyle(p).overflowX !== "visible" && p.getBoundingClientRect().right <= w + 1))
    .slice(0, 5).map((e) => `${e.tagName.toLowerCase()}.${e.className.toString().slice(0, 50)} "${(e.textContent ?? "").slice(0, 30)}" right=${Math.round(e.getBoundingClientRect().right)}`), width);
  expect(wide).toEqual([]);
  expect(s.errors).toEqual([]);
  await page.screenshot({ path: "e2e-out/prochart_phone.png" });
});
