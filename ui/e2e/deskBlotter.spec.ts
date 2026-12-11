import { expect, type Page, test } from "@playwright/test";

// Open positions by contract (user 11 Dec 2026: "By contract default, build it on /admin/positions"): the owner's view.
// Over the book, the day in money, the day if every stop fills, rupees per index point and the account nearest its daily
// loss limit; an alert only when an account needs the owner (a broker logged out with lots open, 75 % of a limit). One row
// per contract across every account, worst first: its % buttons sell that share of each reachable account's lots at once
// (one POST per account, whole lots rounded down, a logged-out broker or a blocked row left out); ▸ opens the accounts,
// each with its own buttons and ⋯ (Lots…, first target, the account's Exit all / Flatten). Rows never move under the finger.
// Stored API answers only; nothing reaches a broker.

const CE = "NIFTY 25600 CE 16 DEC 26";
const PE = "NIFTY 25500 PE 16 DEC 26";
const SX = "SENSEX 84500 PE 18 DEC 26";
const ME = { user: "admin", admin: true, tenants: [{ id: 1, name: "Owner", role: "OWNER", mayAct: true, manages: true, canStop: true }] };

type Row = Record<string, unknown>;
interface P { accountId: number; account: string; tenant: string; positionId: number; symbol: string; lots: number; lotSize?: number;
  entry: number; bid: number; stop: number | null; delta: number; member?: boolean; loggedIn?: boolean; notAtBroker?: boolean;
  strategy?: string }
const row = (o: P): Row => {
  const lot = o.lotSize ?? 65, qty = o.lots * lot;
  return { group: "LIVE", tenantId: o.accountId, tenant: o.tenant, accountId: o.accountId, account: o.account, mode: "LIVE",
    accountMode: "LIVE", broker: "ZERODHA", brokerApp: null, connection: o.loggedIn === false ? "TOKEN_EXPIRED" : "ACTIVE",
    loggedIn: o.loggedIn ?? true, sessionUntil: null, lease: null, positionId: o.positionId, status: "OPEN",
    strategy: o.strategy ?? "oi-burst-cross", source: null, underlying: o.symbol.split(" ")[0], side: "CE", symbol: o.symbol,
    lotSize: lot, quantity: qty, lots: o.lots, entry: o.entry, opened: "2026-12-11T09:49:00", bid: o.bid, ask: o.bid + 0.2,
    quoteAt: null, quoteAgeSec: 1, quoteStale: false, pnl: (o.bid - o.entry) * qty, premiumAtRisk: o.bid * qty, stop: o.stop,
    stopStatus: o.stop == null ? null : "OPEN", stopWorking: o.stop != null,
    atStop: o.stop == null ? -o.entry * qty : (Math.min(o.stop, o.bid) - o.entry) * qty, perPoint: o.delta * qty,
    consent: { given: true, at: null, by: null }, manualTarget: null, targetNeedsReason: o.member ?? false, canExit: true,
    reasonRequired: o.member ?? false, notAtBroker: o.notAtBroker ?? false, exitable: !o.notAtBroker, routeLive: true };
};

// the owner's morning: NIFTY 25600 CE in five accounts (one broker logged out), a SENSEX buy without a stop, a position the
// broker no longer holds, and Suresh at 85 % of his daily loss limit
const POSITIONS: P[] = [
  { accountId: 1, account: "ZERODHA-1", tenant: "Owner", positionId: 11, symbol: CE, lots: 6, entry: 147.25, bid: 141.6, stop: 118, delta: 0.5 },
  { accountId: 21, account: "KOTAK-21", tenant: "Ravi", positionId: 21, symbol: CE, lots: 2, entry: 147.9, bid: 141.6, stop: 118, delta: 0.5, member: true },
  { accountId: 41, account: "KITE-41", tenant: "Meena", positionId: 41, symbol: CE, lots: 3, entry: 147.4, bid: 141.6, stop: 118, delta: 0.5, member: true },
  { accountId: 51, account: "GROWW-51", tenant: "Kiran", positionId: 51, symbol: CE, lots: 2, entry: 148.1, bid: 141.6, stop: 118, delta: 0.5, member: true, loggedIn: false },
  { accountId: 31, account: "UPSTOX-31", tenant: "Anil", positionId: 31, symbol: CE, lots: 1, entry: 146.8, bid: 141.6, stop: 118, delta: 0.5, member: true },
  { accountId: 21, account: "KOTAK-21", tenant: "Ravi", positionId: 22, symbol: SX, lots: 5, lotSize: 20, entry: 220, bid: 236.5, stop: null, delta: -0.5, member: true, strategy: "manual" },
  { accountId: 61, account: "KITE-61", tenant: "Suresh", positionId: 61, symbol: PE, lots: 4, entry: 88, bid: 79.5, stop: 70, delta: -0.42, member: true, notAtBroker: true, strategy: "manual" },
];
const DAYS = [[1, "ZERODHA-1", "Owner", -946, 10000], [21, "KOTAK-21", "Ravi", 2600, 10000], [41, "KITE-41", "Meena", -1200, 8000],
  [51, "GROWW-51", "Kiran", 0, 5000], [31, "UPSTOX-31", "Anil", 1290, 5000], [61, "KITE-61", "Suresh", -2900, 6000]]
  .map(([accountId, account, tenant, closedToday, lossLimit]) => ({ accountId, account, tenantId: accountId, tenant, broker: "ZERODHA",
    mode: "LIVE", closedToday, lossLimit, lossLimitFrom: "account", limitSellsOpen: true }));

const signed = (v: number) => { const r = Math.round(v); return `${r > 0 ? "+" : r < 0 ? "−" : ""}₹${Math.abs(r).toLocaleString("en-IN")}`; };

interface State { posts: { url: string; body: Record<string, unknown> }[]; positions: Row[] }

async function mock(page: Page, opts: { view?: string } = {}): Promise<State> {
  const s: State = { posts: [], positions: POSITIONS.map(row) };
  if (opts.view) {
    const v = opts.view;
    await page.addInitScript((x) => { try { window.localStorage.setItem("exit-desk-view", x); } catch { /* none */ } }, v);
  }
  await page.addInitScript(() => { try { window.localStorage.setItem("exit-desk-scope", "LIVE"); } catch { /* none */ } });
  const json = (body: unknown, status = 200) => ({ status, contentType: "application/json", body: JSON.stringify(body) });
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (req.method() === "POST") {
      s.posts.push({ url: p, body: req.postDataJSON() });
      if (p.endsWith("/exit")) {
        const q = (req.postDataJSON() as { quantity: number | null }).quantity;
        const id = Number(p.split("/")[6]);
        const i = s.positions.findIndex((x) => x.positionId === id);
        if (i >= 0) {
          const lot = s.positions[i].lotSize as number;
          const left = q == null ? 0 : (s.positions[i].quantity as number) - q;
          if (left <= 0) s.positions.splice(i, 1);
          else s.positions[i] = { ...s.positions[i], quantity: left, lots: left / lot };
        }
        return route.fulfill(json({ result: [`${q ?? "all"} sold`], state: "SENT", exitId: `x${s.posts.length}` }));
      }
      return route.fulfill(json({}));
    }
    if (p.startsWith("/api/execution/exits/")) return route.fulfill(json({ result: ["filled at 141.60"], state: "DONE" }));
    if (p === "/api/me") return route.fulfill(json({ mode: "none", user: "local-owner", operator: true, logout: false }));
    if (p === "/api/execution/me") return route.fulfill(json(ME));
    if (p === "/api/execution/accounts") return route.fulfill(json([]));
    if (p === "/api/execution/admin/open-positions") {
      return route.fulfill(json({ at: "2026-12-11T06:12:00", staleQuoteSec: 10, mirrors: [], positions: s.positions, accounts: DAYS }));
    }
    if (p === "/api/sessions/open-positions") return route.fulfill(json([]));
    if (p === "/api/execution/admin/global-target") return route.fulfill(json({ pct: null, on: false, generation: 0, holding: 0, changedNow: 0 }));
    if (p === "/api/alerts") return route.fulfill(json({ active: [], telegram: true }));
    return route.fulfill({ status: 404, contentType: "text/plain", body: "not mocked" });
  });
  return s;
}

const exits = (s: State) => s.posts.filter((x) => x.url.endsWith("/exit"));
const qtyOf = (p: P) => p.lots * (p.lotSize ?? 65);

test.describe("desktop", () => {
  test.use({ viewport: { width: 1536, height: 960 }, isMobile: false, hasTouch: false });
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });

  test("By contract is the default: the strip adds up the day, the stops, the direction and the nearest limit; alerts only for need", async ({ page }) => {
    await mock(page);
    await page.goto("/admin/positions");
    await expect(page.getByRole("radio", { name: "By contract" })).toHaveAttribute("aria-checked", "true");
    const strip = page.getByTestId("risk-strip");
    const closed = DAYS.reduce((t, d) => t + (d.closedToday as number), 0);
    const open = POSITIONS.reduce((t, p) => t + (p.bid - p.entry) * qtyOf(p), 0);
    await expect(strip.getByTestId("strip-day")).toHaveText(signed(closed + open));
    const atStops = POSITIONS.reduce((t, p) => t + (p.stop == null ? -p.entry * qtyOf(p) : (p.stop - p.entry) * qtyOf(p)), 0);
    await expect(strip.getByTestId("strip-if-stops")).toHaveText(signed(closed + atStops));
    await expect(strip).toContainText("1 without a working stop");
    const nifty = POSITIONS.filter((p) => p.symbol.startsWith("NIFTY")).reduce((t, p) => t + p.delta * qtyOf(p), 0);
    await expect(strip).toContainText(`NIFTY ${signed(nifty)}`);
    await expect(strip).toContainText(`SENSEX ${signed(-50)}/pt`);
    // Suresh: −2,900 booked − 2,210 open = −5,110 of 6,000: 85 %
    await expect(strip).toContainText("KITE-61 · Suresh 85 % used");
    const alerts = page.getByRole("alert");
    await expect(alerts).toContainText("GROWW-51 · Kiran: broker logged out with 2 lots open");
    await expect(alerts).toContainText("KITE-61 · Suresh is at 85 % of its daily loss limit");
    // one row per contract, worst first; the CE across five accounts
    const blotter = page.getByTestId("blotter");
    await expect(blotter.locator("tbody > tr")).toHaveCount(3);
    await expect(blotter.locator("tbody > tr").first()).toContainText("NIFTY 25600 CE");
    await expect(blotter.getByTestId(`blotter-group-${CE}`)).toContainText("5 accounts");
    await expect(blotter.getByTestId(`blotter-group-${CE}`)).toContainText("14");
    await expect(blotter.getByTestId(`blotter-group-${CE}`)).toContainText("12 of 14 lots reachable");
    await expect(blotter.getByTestId("blotter-row-22")).toContainText("no stop");
    await expect(blotter.getByTestId("blotter-row-61")).toContainText("not at the broker: book by hand");
    // the exit column is never cut off at a 1536 px desktop: the table fits its card without scrolling
    const [wide, room] = await page.evaluate(() => { const t = document.querySelector('[data-testid="blotter"]')!;
      return [t.scrollWidth, t.parentElement!.clientWidth]; });
    expect(wide).toBeLessThanOrEqual(room);
    await page.screenshot({ path: "e2e-out/ux/built-desk-by-contract.png", fullPage: true });
  });

  test("a contract's 50 % sells half of each reachable account's lots at once: one POST each, the logged-out broker left out", async ({ page }) => {
    const s = await mock(page);
    await page.goto("/admin/positions");
    const group = page.getByTestId(`blotter-group-${CE}`).getByRole("group");
    // ZERODHA 6, KOTAK 2, KITE 3, UPSTOX 1 (GROWW logged out): 25 % = 1, 50 % = 3+1+1+0 = 5, 75 % = 4+1+2+0 = 7, all = 12
    await expect(group.getByRole("button")).toHaveText(["25 %1L", "50 %5L", "75 %7L", "100 %12L"]);
    const below = page.getByTestId("blotter-row-22");
    const y0 = (await below.boundingBox())!.y;
    await group.getByRole("button", { name: /Exit 50 % of NIFTY 25600 CE in every account now \(5 lots\)/ }).click();
    await expect.poll(() => exits(s).length).toBe(3);                      // UPSTOX's half of 1 lot is under a lot: it stays
    const sent = Object.fromEntries(exits(s).map((e) => [e.url, e.body]));
    expect(sent["/api/execution/accounts/1/positions/11/exit"]).toMatchObject({ confirm: "EXIT", quantity: 195, reason: null });
    expect(sent["/api/execution/accounts/21/positions/21/exit"]).toMatchObject({ quantity: 65, reason: "exited by the admin" });
    expect(sent["/api/execution/accounts/41/positions/41/exit"]).toMatchObject({ quantity: 65, reason: "exited by the admin" });
    expect(Object.keys(sent).some((u) => u.includes("/51/"))).toBe(false);
    expect(new Set(exits(s).map((e) => e.body.key)).size).toBe(3);         // each its own key
    // each account's sale in the log, to its fill; the rows below did not move
    const log = page.getByTestId("exit-log");
    await expect(log.getByRole("listitem")).toHaveCount(3);
    await expect(log).toContainText("filled at 141.60");
    expect((await below.boundingBox())!.y).toBe(y0);
    await expect(page.getByRole("dialog")).toHaveCount(0);
    await page.waitForTimeout(400);
    expect(exits(s)).toHaveLength(3);
  });

  test("▸ shows the accounts, each with its own one-click exit, its selection and its ⋯", async ({ page }) => {
    const s = await mock(page);
    await page.goto("/admin/positions");
    await page.getByRole("button", { name: /Show the 5 accounts holding NIFTY 25600 CE/ }).click();
    for (const id of [11, 21, 41, 51, 31]) await expect(page.getByTestId(`blotter-row-${id}`)).toBeVisible();
    await expect(page.getByTestId("blotter-row-51")).toContainText("logged out");
    // one account's own 100 %: all of it, that account only
    await page.getByTestId("quick-exit-41").getByRole("button", { name: /Exit 100 %/ }).click();
    await expect.poll(() => exits(s).length).toBe(1);
    expect(exits(s)[0]).toMatchObject({ url: "/api/execution/accounts/41/positions/41/exit", body: { quantity: null, reason: "exited by the admin" } });
    // the selection feeds the batch
    await page.getByLabel("select NIFTY 25600 CE 16 DEC 26 in ZERODHA-1").check();
    await expect(page.getByRole("button", { name: /Exit selected · LIVE \(1\)/ })).toBeEnabled();
    // ⋯: Lots…, the first target, the account's actions
    await page.getByRole("button", { name: "More for NIFTY 25600 CE 16 DEC 26 in ZERODHA-1" }).click();
    const more = page.getByTestId("row-more-11");
    await expect(more.getByRole("button", { name: /Exit a number of lots/ })).toBeVisible();
    await expect(more.getByRole("button", { name: /Exit all in this account/ })).toBeVisible();
    await expect(more.getByRole("button", { name: "Flatten…" })).toBeVisible();
    await more.getByRole("button", { name: /Exit a number of lots/ }).click();
    await expect(page.getByRole("dialog")).toBeVisible();                   // the sheet for any number of lots
  });

  test("a row that cannot sell says why in a word, and in full behind ⋯", async ({ page }) => {
    await mock(page);
    await page.goto("/admin/positions");
    const r = page.getByTestId("blotter-row-61");
    await expect(r.getByRole("button", { name: /Exit/ })).toHaveCount(0);
    await r.getByRole("button", { name: /^More for / }).click();
    await expect(page.getByTestId("row-more-61")).toContainText("Not at the broker: sold outside the app");
  });

  test("By account keeps the cards, and the choice is remembered", async ({ page }) => {
    await mock(page);
    await page.goto("/admin/positions");
    await page.getByRole("radio", { name: "By account" }).click();
    await expect(page.getByTestId("blotter")).toHaveCount(0);
    await expect(page.getByRole("button", { name: "Exit all in this account" }).first()).toBeVisible();
    await page.reload();
    await expect(page.getByRole("radio", { name: "By account" })).toHaveAttribute("aria-checked", "true");
  });
});

test.describe("phone", () => {
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "iphone-13", "phone checks run once"); });

  test("Open positions by contract on a phone: a card per contract, 44 px buttons, the strip on top", async ({ page }) => {
    await mock(page);
    await page.goto("/admin/positions");
    await expect(page.getByTestId("risk-strip")).toBeVisible();
    const card = page.getByTestId(`blotter-group-${CE}`);
    const buttons = card.getByRole("group").getByRole("button");
    await expect(buttons).toHaveCount(4);
    for (const b of await buttons.all()) expect((await b.boundingBox())!.height).toBeGreaterThanOrEqual(44);
    const ys = await Promise.all((await buttons.all()).map(async (b) => Math.round((await b.boundingBox())!.y)));
    expect(new Set(ys).size).toBe(1);                                      // one row, 100 % included
    await card.getByRole("button", { name: /5 accounts/ }).click();
    await expect(page.getByTestId("blotter-row-21")).toBeVisible();
    await page.screenshot({ path: "e2e-out/ux/built-desk-phone.png", fullPage: true });
  });
});
