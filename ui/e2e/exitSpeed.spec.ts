import { expect, type Page, test } from "@playwright/test";

// Manual exits with no lag (user 3 Dec 2026: "manual exit of live open positions took lot of time today ... I want the
// zero lagging, it should done swiftly"). On 3 Dec the sheets waited 16–114 s between opening and the sale: one sheet
// per account, an Exit button that waited for the preview, and a typed reason for members' accounts. Here: Exit sells
// before the preview answers, an empty reason is sent as the default one, and a symbol held in several LIVE accounts
// is sold in all of them with two clicks. Stored API answers only; nothing reaches a broker.

const SYMBOL = "NIFTY 24650 CE 18 NOV 26";
const ACCOUNTS = [
  { id: 1, tenantId: 1, name: "ZERODHA-1", broker: "ZERODHA", mode: "LIVE", role: "OWNER", enabled: true, allocatedCapital: 100000,
    riskFile: "x", connection: null, lastTurn: null, today: { net: 0, trades: 0, open: 1, liveNet: 0, liveTrades: 0, liveOpen: 1 } },
  { id: 21, tenantId: 2, name: "KOTAK-21", broker: "KOTAK", mode: "LIVE", role: "OWNER", enabled: true, allocatedCapital: 100000,
    riskFile: "x", connection: null, lastTurn: null, today: { net: 0, trades: 0, open: 1, liveNet: 0, liveTrades: 0, liveOpen: 1 } },
  { id: 5, tenantId: 1, name: "PAPER-40", broker: "PAPER", mode: "PAPER", role: "OWNER", enabled: true, allocatedCapital: 500000,
    riskFile: "x", connection: "ACTIVE", lastTurn: null, today: { net: 0, trades: 0, open: 0, liveNet: 0, liveTrades: 0, liveOpen: 0 } },
];
const ME = { user: "owner", admin: true, tenants: [
  { id: 1, name: "Owner", role: "OWNER", mayAct: true, manages: true, canStop: true },
  { id: 2, name: "Member", role: "OWNER", mayAct: true, manages: true, canStop: true }] };
const SUMMARY = { openPnl: 0, atRisk: 0, realisedToday: 0, sinceLiveNet: 0, sinceLiveTrades: 0, sinceLiveFrom: null };
const open = (id: number, quantity: number) => ({ id, strategy: "ma-cross", underlying: "NIFTY", side: "CE", symbol: SYMBOL,
  lotSize: 65, entry: 147.25, opened: "2026-11-18T09:49:00", quantity, status: "OPEN", bid: 141.6, best: 152, stop: 118,
  stopStatus: "OPEN", stopWorking: true, pnl: -2203.5 });
const PREVIEW = { positionId: 87, symbol: SYMBOL, mode: "LIVE", open: 390, lotSize: 65, quantity: 390, lots: 6, remaining: 0,
  entry: 147.25, price: 141.6, priceFrom: "bid", gross: -2200, net: -2240, orders: 1, how: "limit at the bid", warnings: ["Spread 6 %"],
  typeToConfirm: false };

interface State { posts: { url: string; body: Record<string, unknown> }[]; previewDelayMs: number; fail21?: number }

async function mock(page: Page, init: Partial<State> = {}): Promise<State> {
  const s: State = { posts: [], previewDelayMs: 0, ...init };
  const json = (body: unknown, status = 200) => ({ status, contentType: "application/json", body: JSON.stringify(body) });
  const book = (account: string, pos: ReturnType<typeof open>, reasonRequired: boolean) => ({ account, mode: "LIVE", canAct: true,
    canStop: true, killSwitches: [], reasonRequired, bookMode: "LIVE", squareOff: "15:20", summary: SUMMARY, closed: [],
    open: s.posts.some((x) => x.url.includes(`/positions/${pos.id}/exit`)) ? [] : [pos] });
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (req.method() === "POST") {
      s.posts.push({ url: p, body: req.postDataJSON() });
      if (p === "/api/execution/accounts/21/positions/210/exit" && s.fail21) {
        return route.fulfill({ status: s.fail21, contentType: "text/plain", body: s.fail21 === 409 ? "refused" : "bad gateway" });
      }
      if (p.endsWith("/exit")) return route.fulfill(json({ result: [`sold ${p.includes("/87/") ? 390 : 130}`] }));
      return route.fulfill(json({}));
    }
    if (p === "/api/me") return route.fulfill(json({ mode: "none", user: "local-owner", operator: true, logout: false }));
    if (p === "/api/execution/me") return route.fulfill(json(ME));
    if (p === "/api/execution/accounts") return route.fulfill(json(ACCOUNTS));
    if (p === "/api/status") return route.fulfill(json({ status: "RUNNING", feed: "LIVE", feedLagSeconds: 2, account: "PAPER-1",
      dayPnl: 0, strategy: {} }));
    if (p === "/api/execution/accounts/1/live-book") return route.fulfill(json(book("ZERODHA-1", open(87, 390), false)));
    if (p === "/api/execution/accounts/21/live-book") return route.fulfill(json(book("KOTAK-21", open(210, 130), true)));
    if (p === "/api/execution/accounts/5/live-book") {
      return route.fulfill(json({ account: "PAPER-40", mode: "PAPER", canAct: true, killSwitches: [], bookMode: "PAPER",
        summary: SUMMARY, open: [], closed: [] }));
    }
    if (p.endsWith("/exit-preview")) {
      if (s.previewDelayMs > 0) await new Promise((r) => setTimeout(r, s.previewDelayMs));
      return route.fulfill(json(p.includes("/210/") ? { ...PREVIEW, positionId: 210, open: 130, quantity: 130, lots: 2, reasonRequired: true }
        : PREVIEW));
    }
    if (p === "/api/alerts") return route.fulfill(json({ active: [], telegram: true }));
    return route.fulfill({ status: 404, contentType: "text/plain", body: "not mocked" });   // other panels show their note
  });
  return s;
}

// the desktop Overview (/live), where the LIVE books and their exit sheets are; run once, like overview.spec
test.use({ viewport: { width: 1536, height: 960 }, isMobile: false, hasTouch: false });
test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });

test("Live: a symbol held in two LIVE accounts is sold in both with two clicks, each with its own key", async ({ page }) => {
  const s = await mock(page);
  await page.goto("/live");
  const arm = page.getByRole("button", { name: "Exit NIFTY 24650 CE in all 2 accounts" });
  await expect(arm).toBeVisible();
  expect(s.posts.filter((x) => x.url.endsWith("/exit"))).toHaveLength(0);    // the first click only arms it
  await arm.click();
  await expect(page.getByText("ZERODHA-1 390 · KOTAK-21 130", { exact: false })).toBeVisible();
  await page.getByRole("button", { name: "Sell all 520 now" }).click();
  await expect(page.getByText("ZERODHA-1: sold 390 | KOTAK-21: sold 130", { exact: false })).toBeVisible();
  const exits = s.posts.filter((x) => x.url.endsWith("/exit"));
  expect(exits.map((x) => x.url).sort()).toEqual(["/api/execution/accounts/1/positions/87/exit",
    "/api/execution/accounts/21/positions/210/exit"]);
  expect(exits[0].body.key).not.toEqual(exits[1].body.key);
  const kotak = exits.find((x) => x.url.includes("/21/"))!.body;
  expect(kotak).toMatchObject({ confirm: "EXIT", quantity: null, reason: "exited by the admin" });   // member: default reason
  expect(exits.find((x) => x.url.includes("/1/"))!.body).toMatchObject({ reason: null });
  expect(s.posts.filter((x) => x.url.includes("kill"))).toHaveLength(0);                            // no kill switch
});

test("Live: Cancel after arming sells nothing", async ({ page }) => {
  const s = await mock(page);
  await page.goto("/live");
  await page.getByRole("button", { name: "Exit NIFTY 24650 CE in all 2 accounts" }).click();
  await page.getByRole("button", { name: "Cancel" }).first().click();
  await expect(page.getByRole("button", { name: "Exit NIFTY 24650 CE in all 2 accounts" })).toBeVisible();
  expect(s.posts.filter((x) => x.url.endsWith("/exit"))).toHaveLength(0);
});

test("Live: a refused sale says NOT SOLD, an unknown one says to check before retrying", async ({ page }) => {
  for (const [status, text] of [[409, "KOTAK-21: NOT SOLD"], [502, "KOTAK-21: UNKNOWN, check positions before retrying"]] as const) {
    await page.unrouteAll({ behavior: "ignoreErrors" });
    await mock(page, { fail21: status });
    await page.goto("/live");
    await page.getByRole("button", { name: "Exit NIFTY 24650 CE in all 2 accounts" }).click();
    await page.getByRole("button", { name: "Sell all 520 now" }).click();
    await expect(page.getByText("ZERODHA-1: sold 390", { exact: false })).toBeVisible();
    await expect(page.getByText(text, { exact: false })).toBeVisible();
  }
});

test("Live: the account sheet sells before its preview answers, and a member's exit needs no typed reason", async ({ page }) => {
  const s = await mock(page, { previewDelayMs: 4_000 });
  await page.goto("/live");
  const panel = page.locator("section, div").filter({ hasText: "KOTAK-21" }).filter({ has: page.getByRole("button", { name: "Exit all", exact: true }) }).last();
  await panel.getByRole("button", { name: "Exit all", exact: true }).click();
  await expect(page.getByText("Pricing…")).toBeVisible();
  const sell = page.getByRole("button", { name: "Exit 2 lots now" });
  await expect(sell).toBeEnabled();                                          // no wait for the price, no typed reason
  await sell.click();
  await expect.poll(() => s.posts.filter((x) => x.url.endsWith("/21/positions/210/exit")).length).toBe(1);
  expect(s.posts.find((x) => x.url.endsWith("/210/exit"))!.body).toMatchObject({ confirm: "EXIT", reason: "exited by the admin" });
});

// user 3 Dec 2026 ("in Open positions I should be able to quickly choose the percentage of lots")
test("Live: Exit 50 % on a position row opens the sheet with half its lots and sells that", async ({ page }) => {
  const s = await mock(page);
  await page.goto("/live");
  const panel = page.locator("section, div").filter({ hasText: "ZERODHA-1" }).filter({ has: page.getByRole("button", { name: "Exit 50 %" }) }).last();
  await expect(panel.getByRole("button", { name: "Exit 25 %" })).toBeVisible();        // 6 lots: 1, 3 and 4 lots
  await expect(panel.getByRole("button", { name: "Exit 75 %" })).toBeVisible();
  await page.screenshot({ path: "e2e-out/exit-speed-row.png" });
  await panel.getByRole("button", { name: "Exit 50 %" }).click();
  await expect(page.getByRole("button", { name: "50 % · 3 lots" })).toBeVisible();
  await page.screenshot({ path: "e2e-out/exit-speed-sheet.png" });
  await page.getByRole("button", { name: "75 % · 4 lots" }).click();                   // another share in the sheet
  await page.getByRole("button", { name: "50 % · 3 lots" }).click();
  await page.getByRole("button", { name: "Exit 3 lots now" }).click();
  await expect.poll(() => s.posts.filter((x) => x.url.endsWith("/1/positions/87/exit")).length).toBe(1);
  expect(s.posts.find((x) => x.url.endsWith("/87/exit"))!.body).toMatchObject({ confirm: "EXIT", quantity: 195 });
});

test("Live: the all-accounts bar sells a chosen share in every account, whole lots, under 1 lot stays", async ({ page }) => {
  const s = await mock(page);
  await page.goto("/live");
  await page.getByRole("group", { name: "Share of NIFTY 24650 CE to sell" }).getByRole("button", { name: "50 %" }).click();
  await page.getByRole("button", { name: "Exit 50 % of NIFTY 24650 CE in all 2 accounts" }).click();
  await expect(page.getByText("ZERODHA-1 195 of 390 · KOTAK-21 65 of 130", { exact: false })).toBeVisible();
  await page.screenshot({ path: "e2e-out/exit-speed-bar.png" });
  await page.getByRole("button", { name: "Sell 50 %: 260 now" }).click();
  await expect.poll(() => s.posts.filter((x) => x.url.endsWith("/exit")).length).toBe(2);
  const q = Object.fromEntries(s.posts.map((x) => [x.url, x.body.quantity]));
  expect(q).toEqual({ "/api/execution/accounts/1/positions/87/exit": 195, "/api/execution/accounts/21/positions/210/exit": 65 });
});

test("Live: 25 % in the bar leaves a 2-lot account open and sells 1 lot of the 6-lot one", async ({ page }) => {
  const s = await mock(page);
  await page.goto("/live");
  await page.getByRole("group", { name: "Share of NIFTY 24650 CE to sell" }).getByRole("button", { name: "25 %" }).click();
  await page.getByRole("button", { name: "Exit 25 % of NIFTY 24650 CE in all 2 accounts" }).click();
  await expect(page.getByText("KOTAK-21 stays (under 1 lot)", { exact: false })).toBeVisible();
  await page.getByRole("button", { name: "Sell 25 %: 65 now" }).click();
  await expect.poll(() => s.posts.filter((x) => x.url.endsWith("/exit")).length).toBe(1);
  expect(s.posts[0]).toMatchObject({ url: "/api/execution/accounts/1/positions/87/exit", body: { quantity: 65 } });
});

// user 3 Dec 2026 ("why exit everything button turns on kill switches, as admin I will decide when to exit from positions"):
// the exit desk's Exit everything sells and stops nothing else unless the admin ticks it, and needs no typed reason
const desk = (accountId: number, account: string, positionId: number, quantity: number) => ({ group: "LIVE", tenantId: accountId,
  tenant: account, accountId, account, mode: "LIVE", accountMode: "LIVE", broker: "ZERODHA", brokerApp: "kite-1", connection: "ACTIVE",
  loggedIn: true, sessionUntil: null, lease: "fresh", positionId, status: "OPEN", strategy: "ma-cross", source: null, underlying: "NIFTY",
  side: "CE", symbol: SYMBOL, lotSize: 65, quantity, lots: quantity / 65, entry: 147.25, opened: "2026-11-18T09:49:00", bid: 141.6,
  ask: 141.8, quoteAt: null, quoteAgeSec: 1, quoteStale: false, pnl: -2203.5, premiumAtRisk: 55000, stop: 118, stopStatus: "OPEN",
  consent: { given: true, at: null, by: null } });

test("Exit desk: Exit everything stops nothing by default and needs no typed reason", async ({ page }) => {
  const posts: { url: string; body: Record<string, unknown> }[] = [];
  const json = (body: unknown, status = 200) => ({ status, contentType: "application/json", body: JSON.stringify(body) });
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (req.method() === "POST") {
      posts.push({ url: p, body: req.postDataJSON() });
      if (p === "/api/execution/admin/exit-batch") {
        return route.fulfill(json({ batchId: "b1", status: "RUNNING", count: 2, answered: 0, killAfter: false, killed: [], killFailed: {},
          order: [87, 210], results: [null, null], startedAt: "2026-11-18T10:00:00", finishedAt: null, globalLive: null, scope: "LIVE" }, 202));
      }
      return route.fulfill(json({}));
    }
    if (p === "/api/execution/admin/exit-batch/b1") {
      return route.fulfill(json({ batchId: "b1", status: "DONE", count: 2, answered: 2, killAfter: false, killed: [], killFailed: {},
        order: [87, 210], results: [87, 210].map((id) => ({ accountId: id === 87 ? 1 : 21, account: id === 87 ? "ZERODHA-1" : "KOTAK-21",
          positionId: id, symbol: SYMBOL, mode: "LIVE", outcome: "SOLD", detail: null, lines: [] })),
        startedAt: "2026-11-18T10:00:00", finishedAt: "2026-11-18T10:00:01", globalLive: null, scope: "LIVE" }));
    }
    if (p === "/api/me") return route.fulfill(json({ mode: "none", user: "local-owner", operator: true, logout: false }));
    if (p === "/api/execution/me") return route.fulfill(json(ME));
    if (p === "/api/execution/accounts") return route.fulfill(json(ACCOUNTS));
    if (p === "/api/execution/admin/open-positions") {
      return route.fulfill(json({ at: "2026-11-18T10:00:00", staleQuoteSec: 10, mirrors: [],
        positions: [desk(1, "ZERODHA-1", 87, 390), desk(21, "KOTAK-21", 210, 130)] }));
    }
    if (p === "/api/sessions/open-positions") return route.fulfill(json([]));
    if (p === "/api/execution/admin/global-target") return route.fulfill(json({ pct: null, on: false, generation: 0, holding: 0, changedNow: 0 }));
    if (p === "/api/alerts") return route.fulfill(json({ active: [], telegram: true }));
    return route.fulfill({ status: 404, contentType: "text/plain", body: "not mocked" });
  });
  await page.goto("/admin/positions");
  await page.getByRole("radio", { name: "LIVE (2)" }).click();
  await page.getByRole("button", { name: "Exit everything · LIVE (2)" }).click();
  const sheet = page.getByRole("dialog");
  await expect(sheet.getByRole("checkbox", { name: /Also stop new entries on the LIVE accounts/ })).not.toBeChecked();
  const global = sheet.getByRole("checkbox", { name: /GLOBAL_LIVE/ });
  if (await global.count()) await expect(global).not.toBeChecked();
  await sheet.getByRole("checkbox", { name: "Confirm the LIVE sale" }).check();   // the one LIVE tick stays
  const go = sheet.getByRole("button", { name: /^Exit everything/ });
  await expect(go).toBeEnabled();                                            // no typed reason
  await go.click();
  await expect.poll(() => posts.filter((x) => x.url === "/api/execution/admin/exit-batch").length).toBe(1);
  expect(posts.find((x) => x.url === "/api/execution/admin/exit-batch")!.body).toMatchObject({ killAfter: false, killPaper: false,
    globalLive: false, reason: "exited by the admin" });
  expect(posts.filter((x) => x.url.includes("kill-switch") || x.url.includes("stop"))).toEqual([]);   // nothing stopped
  await expect(sheet.getByText("No kill switch: the accounts keep trading.")).toBeVisible();
});
