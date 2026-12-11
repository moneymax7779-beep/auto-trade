import { expect, type Page, test } from "@playwright/test";

// The Overview's real money (user 11 Dec 2026, option A: "as a owner I can see and understand quickly"): right under the
// key numbers, a strip (the day, the day if every stop fills, rupees per index point, the account nearest its limit) and
// one row per contract across the LIVE accounts, worst first; its % buttons sell that share in every account (the old
// "Exit X in all accounts" bar); ⋯ on an account's row keeps Choose lots…, Book the exit, the first target and the spot
// exit; each account keeps a compact panel for its kill switches and closed trades; PAPER-1 is one folded line.
// Stored API answers only; nothing reaches a broker.

const CE = "NIFTY 25600 CE 16 DEC 26";
const PE = "NIFTY 25550 PE 16 DEC 26";
const SX = "SENSEX 84500 PE 18 DEC 26";
const acct = (id: number, name: string, broker: string) => ({ id, tenantId: 1, name, broker, mode: "LIVE", role: "OWNER", enabled: true,
  allocatedCapital: 100000, riskFile: "x", connection: null, lastTurn: null,
  today: { net: 0, trades: 0, open: 1, liveNet: 0, liveTrades: 0, liveOpen: 1 } });
const ACCOUNTS = [acct(1, "ZERODHA-1", "ZERODHA"), acct(21, "KOTAK-21", "KOTAK"), acct(31, "UPSTOX-31", "UPSTOX")];
const ME = { user: "owner", admin: true, tenants: [{ id: 1, name: "Owner", role: "OWNER", mayAct: true, manages: true, canStop: true }] };
const pos = (id: number, symbol: string, lots: number, entry: number, bid: number, stop: number | null, delta: number, lot = 65,
  extra: Record<string, unknown> = {}) => ({ id, strategy: symbol === SX ? "manual" : symbol === PE ? "ma-cross" : "oi-burst-cross",
  underlying: symbol.split(" ")[0], side: symbol.includes(" CE ") ? "CE" : "PE", symbol, lotSize: lot, entry, opened: "2026-12-11T09:49:00",
  quantity: lots * lot, status: "OPEN", bid, best: bid + 6, stop, stopStatus: stop == null ? null : "OPEN", stopWorking: stop != null,
  pnl: (bid - entry) * lots * lot, pnlPct: (bid / entry - 1) * 100, perPoint: delta * lots * lot, ...extra });
const BOOKS: Record<number, { account: string; realised: number; open: ReturnType<typeof pos>[]; reasonRequired?: boolean;
  kills?: { id: number; text: string; releasable: boolean }[] }> = {
  1: { account: "ZERODHA-1", realised: -946, open: [pos(11, CE, 6, 147.25, 141.6, 118, 0.5),
    pos(12, PE, 3, 96.4, 104.15, 80, -0.45, 65, { manualTarget: { pct: 20, price: 115.68, status: "WAITING" },
      strategyExitedAt: "2026-12-11T11:02:00" })] },
  // the SENSEX stop was rejected at the broker: on record, not working
  21: { account: "KOTAK-21", realised: 2600, open: [pos(21, CE, 2, 147.9, 141.6, 118, 0.5),
    pos(22, SX, 5, 220, 236.5, 200, -0.5, 20, { stopStatus: "REJECTED", stopWorking: false })],
    reasonRequired: true, kills: [{ id: 7, text: "ACCOUNT: daily loss limit reached (released by owner)", releasable: true }] },
  31: { account: "UPSTOX-31", realised: 1290, open: [pos(31, CE, 1, 146.8, 141.6, 118, 0.5)] },
};

interface State { posts: { url: string; body: Record<string, unknown> }[]; failFollow21?: boolean }

async function mock(page: Page, init: Partial<State> = {}): Promise<State> {
  const s: State = { posts: [], ...init };
  await page.addInitScript(() => { try { window.localStorage.removeItem("overview-paper-open"); } catch { /* none */ } });
  const json = (body: unknown, status = 200) => ({ status, contentType: "application/json", body: JSON.stringify(body) });
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (req.method() === "POST") {
      s.posts.push({ url: p, body: req.postDataJSON() });
      const m = /\/accounts\/(\d+)\/positions\/\d+\/exit$/.exec(p);
      if (m) return route.fulfill(json({ state: "SENT", exitId: `x${m[1]}-${s.posts.length}`, result: ["sent"] }));
      return route.fulfill(json({}));
    }
    if (p.startsWith("/api/execution/exits/x21-") && s.failFollow21) {
      return route.fulfill(json({ state: "FAILED", result: ["the broker rejected the sale"] }));   // accepted, then refused
    }
    if (p.startsWith("/api/execution/exits/")) return route.fulfill(json({ state: "DONE", result: ["filled at 141.60"] }));
    if (p === "/api/me") return route.fulfill(json({ mode: "none", user: "local-owner", operator: true, logout: false }));
    if (p === "/api/execution/me") return route.fulfill(json(ME));
    if (p === "/api/execution/accounts") return route.fulfill(json(ACCOUNTS));
    if (p === "/api/execution/overview/limits") {
      return route.fulfill(json([{ id: 1, lossLimit: 10000 }, { id: 21, lossLimit: 4000 }, { id: 31, lossLimit: 5000 }]));
    }
    const m = /^\/api\/execution\/accounts\/(\d+)\/live-book$/.exec(p);
    if (m) {
      const b = BOOKS[Number(m[1])];
      return route.fulfill(json({ account: b.account, mode: "LIVE", canAct: true, canStop: true, killSwitches: b.kills ?? [],
        reasonRequired: b.reasonRequired ?? false, bookMode: "LIVE", squareOff: "15:20", closed: [], open: b.open,
        summary: { openPnl: b.open.reduce((t, x) => t + x.pnl, 0), atRisk: 0, realisedToday: b.realised, sinceLiveNet: 52000,
          sinceLiveTrades: 41, sinceLiveFrom: "2026-11-04" } }));
    }
    if (p === "/api/status") {
      return route.fulfill(json({ status: "RUNNING", session: 1300, account: "PAPER-1", date: "2026-12-11", feed: "UPSTOX",
        feedLagSeconds: 0.4, dayPnl: 0, strategy: {}, openPositions: [{ strategy: "oi-burst-cross", symbol: CE, underlying: "NIFTY",
          side: "CE", quantity: 650, averageCost: 147, bid: 141.4, unrealised: -3640, opened: "09:49:00", lotSize: 65 }],
        closedPositions: [] }));
    }
    if (p === "/api/alerts") return route.fulfill(json({ active: [], telegram: true }));
    return route.fulfill({ status: 404, contentType: "text/plain", body: "not mocked" });
  });
  return s;
}

const qty = (p: ReturnType<typeof pos>) => p.quantity;
const signed = (v: number) => { const r = Math.round(v); return `${r > 0 ? "+" : r < 0 ? "−" : ""}₹${Math.abs(r).toLocaleString("en-IN")}`; };

test.describe("desktop", () => {
  test.use({ viewport: { width: 1536, height: 960 }, isMobile: false, hasTouch: false });
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });

  test("real money in one strip and one table by contract; the pink bar's sale is the contract row's; PAPER-1 folded", async ({ page }) => {
    const s = await mock(page);
    await page.goto("/live");
    const all = Object.values(BOOKS).flatMap((b) => b.open);
    const closed = Object.values(BOOKS).reduce((t, b) => t + b.realised, 0);
    const strip = page.getByTestId("risk-strip");
    await expect(strip.getByTestId("strip-day")).toHaveText(signed(closed + all.reduce((t, p) => t + p.pnl, 0)));
    await expect(strip.getByTestId("strip-if-stops")).toHaveText(signed(closed + all.reduce((t, p) => t + (!p.stopWorking || p.stop == null
      ? -p.entry * qty(p) : (Math.min(p.stop, p.bid) - p.entry) * qty(p)), 0)));
    await expect(strip).toContainText("1 without a working stop");
    // KOTAK-21: +2,600 booked + (−819 + 1,650) open, nowhere near its 4,000; ZERODHA-1: −946 − 1,692 of 10,000
    await expect(strip).toContainText("Nearest daily loss limit");
    await expect(strip).toContainText("ZERODHA-1");
    const blotter = page.getByTestId("blotter");
    await expect(blotter.locator("tbody > tr")).toHaveCount(3);                // 3 contracts, not 5 cards
    await expect(blotter.getByTestId(`blotter-group-${CE}`)).toContainText("3 accounts");
    // the old bar is gone; the contract row sells in every account: 50 % of 6 / 2 / 1 lots = 3 + 1 + 0
    await expect(page.getByText(/in all 3 accounts now/)).toHaveCount(0);
    await blotter.getByRole("button", { name: "Exit 50 % of NIFTY 25600 CE in every account now (4 lots)" }).click();
    await expect.poll(() => s.posts.filter((x) => x.url.endsWith("/exit")).length).toBe(2);
    const sent = Object.fromEntries(s.posts.map((x) => [x.url, x.body]));
    expect(sent["/api/execution/accounts/1/positions/11/exit"]).toMatchObject({ quantity: 195, reason: null });
    expect(sent["/api/execution/accounts/21/positions/21/exit"]).toMatchObject({ quantity: 65, reason: "exited by the admin" });
    await expect(page.getByTestId("exit-log").getByRole("listitem")).toHaveCount(2);
    // each account keeps its kill switches and closed trades, without its open cards
    await expect(page.getByText("ACCOUNT: daily loss limit reached (released by owner)")).toBeVisible();
    await expect(page.getByRole("button", { name: /^Closed today/ }).first()).toBeVisible();
    // PAPER-1 is one line until opened
    const paper = page.getByRole("button", { name: /PAPER-1 · the live set's own paper · 1 open/ });
    await expect(paper).toHaveAttribute("aria-expanded", "false");
    await expect(page.getByRole("heading", { name: /Positions · PAPER-1/ })).toHaveCount(0);
    // the table comes before the equity curve and the index cards (they share a row)
    const tableY = (await blotter.boundingBox())!.y;
    const indicesY = (await page.getByRole("region", { name: "Indices" }).boundingBox())!.y;
    expect(tableY).toBeLessThan(indicesY);
    await page.screenshot({ path: "e2e-out/ux/built-live-desktop.png", fullPage: true });
  });

  test("⋯ keeps a position's other controls: Choose lots…, Book the exit, the first target, the spot exit", async ({ page }) => {
    await mock(page);
    await page.goto("/live");
    await page.getByRole("button", { name: `More for ${PE} in ZERODHA-1` }).click();
    await expect(page.getByRole("button", { name: "Choose lots…" })).toBeVisible();
    await expect(page.getByRole("button", { name: /Sold it in Kite\? Book the exit/ })).toBeVisible();
    await expect(page.getByText(/115\.68/).first()).toBeVisible();          // its first target
    // no second set of % buttons inside ⋯
    await expect(page.getByTestId("quick-exit-12")).toHaveCount(1);
  });
});

test.describe("phone", () => {
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "iphone-13", "phone checks run once"); });

  test("the Overview's real money on a phone: the strip, then a card per contract with 44 px buttons", async ({ page }) => {
    await mock(page);
    await page.goto("/live");
    await expect(page.getByTestId("risk-strip")).toBeVisible();
    const card = page.getByTestId(`blotter-group-${CE}`);
    for (const b of await card.getByRole("group").getByRole("button").all()) {
      expect((await b.boundingBox())!.height).toBeGreaterThanOrEqual(44);
    }
    await page.screenshot({ path: "e2e-out/ux/built-live-phone.png", fullPage: true });
  });
});

test.describe("desktop review 11 Dec", () => {
  test.use({ viewport: { width: 1536, height: 960 }, isMobile: false, hasTouch: false });
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });

  test("the old cards' warnings are on the rows: strategy exited, a stop on record that is not working", async ({ page }) => {
    await mock(page);
    await page.goto("/live");
    const pe = page.getByTestId("blotter-row-12");
    await expect(pe).toContainText("strategy exited");
    await expect(pe.getByText("⚠ strategy exited")).toHaveAttribute("title", /ma-cross exited this contract at 11:02:00; nothing will close it/);
    const sx = page.getByTestId("blotter-row-22");
    await expect(sx).toContainText("stop not working");
    await expect(sx).not.toContainText("no stop");
  });

  test("the contract row's word follows each sale to its end: accepted, then refused, says CHECK, not sent ✓", async ({ page }) => {
    await mock(page, { failFollow21: true });
    await page.goto("/live");
    await page.getByRole("button", { name: /^Exit 50 % of NIFTY 25600 CE in every account now/ }).click();
    const word = page.getByTestId(`blotter-group-${CE}`).getByRole("status");
    await expect(word).toHaveText("CHECK");
    await expect(page.getByTestId("exit-log").getByRole("listitem").filter({ hasText: "KOTAK-21" })).toContainText("the broker rejected the sale");
    await expect(page.getByTestId("exit-log").getByRole("listitem").filter({ hasText: "ZERODHA-1" })).toContainText("filled at 141.60");
  });

  test("an account whose positions are not in the table keeps its full panel (no open position hidden)", async ({ page }) => {
    await mock(page);
    // UPSTOX-31 here is a mirror of the engine session: its rows are read-only and not in the table (the route added
    // last is tried first)
    await page.route("**/api/execution/accounts/31/live-book?*", (route) => route.fulfill({ status: 200, contentType: "application/json",
      body: JSON.stringify({ account: "UPSTOX-31", mode: "LIVE", canAct: false, canStop: false, killSwitches: [], reasonRequired: false,
        bookMode: "LIVE", mirrorOf: "NOT-RUNNING", squareOff: "15:20", closed: [], open: [],
        summary: { openPnl: 0, atRisk: 0, realisedToday: 0, sinceLiveNet: 0, sinceLiveTrades: 0, sinceLiveFrom: null } }) }));
    await page.goto("/live");
    await expect(page.getByTestId("blotter").locator("tbody")).not.toContainText("UPSTOX-31");
    const panel = page.locator("section").filter({ has: page.getByRole("heading", { name: /positions · UPSTOX-31/ }) }).last();
    await expect(panel.getByRole("button", { name: /^Open 0/ })).toBeVisible();          // the full panel's tabs
  });
});

