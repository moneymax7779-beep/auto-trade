import { expect, type Page, test } from "@playwright/test";

// The Open positions page's one-click % exits (user 11 Dec 2026: "eventually everything exit related has to be done from
// Open Positions page"): each LIVE and paper position sells 25 / 50 / 75 / 100 % of its lots on one click, as the
// Overview does (QuickExitButtons): one POST per click, whole lots rounded down, 100 % sends no quantity, no sheet, no
// preview, no typed word; one optional reason at the top for members' accounts (empty: the admin's default). Each click
// is logged at the top to its fill, also after its row has gone. Not offered where the exit cannot sell (the broker no
// longer holds it; an entry of the other book than the account trades now; under reconciliation). Phone widths get 44 px
// buttons. Stored API answers only; nothing reaches a broker.

const SYMBOL = "NIFTY 24650 CE 18 NOV 26";
const ME = { user: "admin", admin: true, tenants: [{ id: 1, name: "Owner", role: "OWNER", mayAct: true, manages: true, canStop: true }] };
const ACCOUNTS = [{ id: 1, tenantId: 1, name: "ZERODHA-1", broker: "ZERODHA", mode: "LIVE", role: "OWNER", enabled: true,
  allocatedCapital: 100000, riskFile: "x", connection: null, lastTurn: null,
  today: { net: 0, trades: 0, open: 1, liveNet: 0, liveTrades: 0, liveOpen: 1 } }];

type Row = Record<string, unknown>;
const row = (o: { accountId: number; account: string; positionId: number; lots: number; group?: "LIVE" | "PAPER";
  broker?: string; accountMode?: string; reasonRequired?: boolean; notAtBroker?: boolean; exitable?: boolean; symbol?: string;
  status?: string }): Row => {
  const group = o.group ?? "LIVE";
  return { group, tenantId: o.accountId, tenant: `t-${o.account}`, accountId: o.accountId, account: o.account, mode: group,
    accountMode: o.accountMode ?? group, broker: o.broker ?? (group === "LIVE" ? "ZERODHA" : "PAPER"), brokerApp: null,
    connection: "ACTIVE", loggedIn: group === "LIVE" ? true : null, sessionUntil: null, lease: null, positionId: o.positionId,
    status: o.status ?? "OPEN", strategy: "ma-cross", source: null, underlying: "NIFTY", side: "CE", symbol: o.symbol ?? SYMBOL, lotSize: 65,
    quantity: o.lots * 65, lots: o.lots, entry: 147.25, opened: "2026-12-11T09:49:00", bid: 141.6, ask: 141.8, quoteAt: null,
    quoteAgeSec: 1, quoteStale: false, pnl: -100, premiumAtRisk: 10000, stop: 118, stopStatus: "OPEN",
    consent: { given: true, at: null, by: null }, manualTarget: null, targetNeedsReason: o.reasonRequired ?? false,
    canExit: true, reasonRequired: o.reasonRequired ?? false, notAtBroker: o.notAtBroker ?? false, exitable: o.exitable ?? true,
    routeLive: (o.broker ?? (group === "LIVE" ? "ZERODHA" : "PAPER")) !== "PAPER" && (o.accountMode ?? group) === "LIVE" };
};

interface State { posts: { url: string; body: Record<string, unknown> }[] }

async function mock(page: Page, positions: Row[]): Promise<State> {
  const s: State = { posts: [] };
  // these checks are on the page "By account" (one card per account); By contract, the default since 11 Dec 2026, has its own
  await page.addInitScript(() => { try { window.localStorage.setItem("exit-desk-view", "ACCOUNT"); } catch { /* none */ } });
  const json = (body: unknown, status = 200) => ({ status, contentType: "application/json", body: JSON.stringify(body) });
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (req.method() === "POST") {
      s.posts.push({ url: p, body: req.postDataJSON() });
      if (p.endsWith("/exit")) {
        const q = (req.postDataJSON() as { quantity: number | null }).quantity;
        // the sale as the server books it: a part leaves the rest open, all of it closes the row
        const id = Number(p.split("/")[6]);
        const i = positions.findIndex((x) => x.positionId === id);
        if (i >= 0) {
          const left = q == null ? 0 : (positions[i].quantity as number) - q;
          if (left <= 0) positions.splice(i, 1);
          else positions[i] = { ...positions[i], quantity: left, lots: left / 65 };
        }
        return route.fulfill(json({ result: [`${q ?? "all"} sold at 141.60`], state: "SENT", exitId: `x${s.posts.length}` }));
      }
      return route.fulfill(json({}));
    }
    if (p.startsWith("/api/execution/exits/")) return route.fulfill(json({ result: ["filled at 141.60"], state: "DONE" }));
    if (p === "/api/me") return route.fulfill(json({ mode: "none", user: "local-owner", operator: true, logout: false }));
    if (p === "/api/execution/me") return route.fulfill(json(ME));
    if (p === "/api/execution/accounts") return route.fulfill(json(ACCOUNTS));
    if (p === "/api/execution/admin/open-positions") {
      return route.fulfill(json({ at: "2026-12-11T04:00:00", staleQuoteSec: 10, mirrors: [], positions }));
    }
    if (p === "/api/sessions/open-positions") return route.fulfill(json([]));
    if (p === "/api/execution/admin/global-target") return route.fulfill(json({ pct: null, on: false, generation: 0, holding: 0, changedNow: 0 }));
    if (p.endsWith("/exit-preview")) {
      return route.fulfill(json({ positionId: 0, symbol: SYMBOL, mode: "LIVE", open: 325, lotSize: 65, quantity: 325, lots: 5,
        remaining: 0, entry: 147.25, price: 141.6, priceFrom: "bid", gross: -1800, net: -1850, orders: 1, how: "limit at the bid",
        warnings: [], typeToConfirm: false }));
    }
    if (p === "/api/alerts") return route.fulfill(json({ active: [], telegram: true }));
    return route.fulfill({ status: 404, contentType: "text/plain", body: "not mocked" });
  });
  return s;
}

const exits = (s: State) => s.posts.filter((x) => x.url.endsWith("/exit"));

test.use({ viewport: { width: 1536, height: 960 }, isMobile: false, hasTouch: false });
test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "checks run once"); });

test("Open positions: 50 % of a member's LIVE position is one click, one POST of half the lots in whole lots, no typing", async ({ page }) => {
  const s = await mock(page, [row({ accountId: 21, account: "KOTAK-21", positionId: 210, lots: 5, reasonRequired: true })]);
  await page.goto("/admin/positions");
  await page.getByRole("radio", { name: "LIVE (1)" }).click();
  const quick = page.getByTestId("quick-exit-210");
  await expect(quick.getByRole("group").getByRole("button")).toHaveText(["25 %1L", "50 %2L", "75 %3L", "Exit 100 %5L"]);
  // one page-level reason, never a box per row
  await expect(quick.getByRole("textbox")).toHaveCount(0);
  await quick.getByRole("button", { name: /Exit 50 % of NIFTY 24650 CE now \(2 lots\)/ }).click();
  await expect.poll(() => exits(s).length).toBe(1);
  expect(exits(s)[0].url).toBe("/api/execution/accounts/21/positions/210/exit");
  // 5 lots: half is 2 lots (rounded down) = 130 qty; empty reason: the admin's default on a member's account
  expect(exits(s)[0].body).toMatchObject({ confirm: "EXIT", quantity: 130, reason: "exited by the admin" });
  expect(typeof exits(s)[0].body.key).toBe("string");
  await expect(quick.getByRole("status")).toContainText(/sent to the broker|filled/);
  // the rest stays open and the buttons follow it: 3 lots left (25 % of 3 is under a lot: not offered)
  await expect(quick.getByRole("group").getByRole("button")).toHaveText(["50 %1L", "75 %2L", "Exit 100 %3L"]);
  // nothing asked: no sheet, no preview, no typed word
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect(page.getByPlaceholder(/^Type /)).toHaveCount(0);
  expect(s.posts.filter((x) => !x.url.endsWith("/exit"))).toEqual([]);
  await page.waitForTimeout(500);
  expect(exits(s)).toHaveLength(1);                                          // one click, one sale
});

test("Open positions: the reason typed at the top goes with each one-click exit on a member's account", async ({ page }) => {
  const s = await mock(page, [row({ accountId: 21, account: "KOTAK-21", positionId: 210, lots: 4, reasonRequired: true })]);
  await page.goto("/admin/positions");
  await page.getByRole("radio", { name: "LIVE (1)" }).click();
  await page.getByLabel("Reason for one-click exits on members' accounts (optional)").fill("margin call");
  await page.getByTestId("quick-exit-210").getByRole("button", { name: /Exit 25 %/ }).click();
  await expect.poll(() => exits(s).length).toBe(1);
  expect(exits(s)[0].body).toMatchObject({ quantity: 65, reason: "margin call" });
});

test("Open positions: 100 % sends no quantity, its fill stays logged after the row closes, and paper has the same buttons", async ({ page }) => {
  const s = await mock(page, [row({ accountId: 1, account: "ZERODHA-1", positionId: 87, lots: 6 }),
    row({ accountId: 5, account: "PAPER-40", positionId: 501, lots: 4, group: "PAPER" })]);
  await page.goto("/admin/positions");
  await page.getByRole("radio", { name: "Both (2)" }).click();
  // own accounts: no reason box at all
  await expect(page.getByLabel(/Reason for one-click exits/)).toHaveCount(0);
  await page.getByTestId("quick-exit-87").getByRole("button", { name: /Exit 100 % of .* now \(all 6 lots\)/ }).click();
  await expect.poll(() => exits(s).length).toBe(1);
  expect(exits(s)[0].url).toBe("/api/execution/accounts/1/positions/87/exit");
  expect(exits(s)[0].body).toMatchObject({ confirm: "EXIT", quantity: null, reason: null });   // own account: no reason
  // the row is gone (sold), its answer is not: the log keeps it to the fill
  await expect(page.getByTestId("quick-exit-87")).toHaveCount(0);
  const log = page.getByTestId("exit-log");
  await expect(log).toContainText("ZERODHA-1");
  await expect(log).toContainText("100 % (6 lots)");
  await expect(log).toContainText("filled at 141.60");
  await page.getByTestId("quick-exit-501").getByRole("button", { name: /Exit 25 % of .* now \(1 lot\)/ }).click();
  await expect.poll(() => exits(s).length).toBe(2);
  expect(exits(s)[1].url).toBe("/api/execution/accounts/5/positions/501/exit");
  expect(exits(s)[1].body).toMatchObject({ quantity: 65 });
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect(log.getByRole("listitem")).toHaveCount(2);
  await expect(log.getByRole("listitem").first()).toContainText("PAPER-40");   // newest first
  // an exit still on its way stays through "Clear finished"; a filled one goes
  await expect(log.getByRole("listitem").first()).toContainText(/sent to the broker|filled/);
  await expect(log.getByRole("listitem").nth(1)).toContainText("filled at 141.60");
  await expect(log.getByRole("listitem").first()).toContainText("filled at 141.60");
  await page.getByRole("button", { name: "Clear finished" }).click();
  await expect(log).toHaveCount(0);
});

test("Open positions: Lots… stays put while the answer appears beside the buttons", async ({ page }) => {
  await mock(page, [row({ accountId: 1, account: "ZERODHA-1", positionId: 87, lots: 6 })]);
  await page.goto("/admin/positions");
  await page.getByRole("radio", { name: "LIVE (1)" }).click();
  const lots = page.getByRole("button", { name: `Exit a number of lots of ${SYMBOL}` });
  const before = (await lots.boundingBox())!;
  await page.getByTestId("quick-exit-87").getByRole("button", { name: /Exit 25 %/ }).click();
  await expect(page.getByTestId("quick-exit-87").getByRole("status")).toContainText("filled");
  const after = (await lots.boundingBox())!;
  // the row does not move (no card above it), Lots… not pushed by the answer; the lot labels may change a glyph width
  expect(after.y).toBe(before.y);
  expect(Math.abs(after.x - before.x)).toBeLessThan(2);
});

test("Open positions: no quick exit where it cannot sell; Lots… keeps the sheet; the batch actions stay", async ({ page }) => {
  await mock(page, [row({ accountId: 1, account: "ZERODHA-1", positionId: 87, lots: 5 }),
    row({ accountId: 1, account: "ZERODHA-1", positionId: 88, lots: 2, notAtBroker: true, exitable: false, symbol: "NIFTY 24700 CE 18 NOV 26" }),
    row({ accountId: 1, account: "ZERODHA-1", positionId: 89, lots: 2, status: "RECONCILIATION_REQUIRED", exitable: false,
      symbol: "NIFTY 24900 CE 18 NOV 26" }),
    row({ accountId: 9, account: "KITE-9", positionId: 90, lots: 2, group: "PAPER", broker: "ZERODHA", accountMode: "LIVE",
      exitable: false, symbol: "NIFTY 24800 PE 18 NOV 26" }),
    row({ accountId: 7, account: "KITE-7", positionId: 91, lots: 2, accountMode: "DRY_RUN", exitable: false,
      symbol: "NIFTY 24850 PE 18 NOV 26" })]);
  await page.goto("/admin/positions");
  await page.getByRole("radio", { name: "Both (5)" }).click();
  await expect(page.getByTestId("quick-exit-87")).toBeVisible();
  for (const id of [88, 89, 90, 91]) await expect(page.getByTestId(`quick-exit-${id}`)).toHaveCount(0);
  await expect(page.getByText(/Not at the broker: sold outside the app/)).toBeVisible();
  await expect(page.getByText(/Our record and the broker's disagree: an exit sells nothing until it is reconciled/)).toBeVisible();
  await expect(page.getByText(/A PAPER entry while KITE-9 trades LIVE now: its exit would be a real order/)).toBeVisible();
  await expect(page.getByText(/Entered LIVE, but KITE-7 trades DRY_RUN now: .* Sell it in the broker app/)).toBeVisible();
  // only the sellable row keeps Lots…
  await expect(page.getByRole("button", { name: /^Exit a number of lots of/ })).toHaveCount(1);
  await page.getByRole("button", { name: `Exit a number of lots of ${SYMBOL}` }).click();
  const sheet = page.getByRole("dialog");
  await expect(sheet.getByRole("group", { name: "How much to exit" })).toBeVisible();
  await sheet.getByRole("button", { name: "Cancel" }).click();
  for (const name of [/^Exit selected · LIVE \+ PAPER/, /^Exit everything · LIVE \+ PAPER/]) {
    await expect(page.getByRole("button", { name })).toBeVisible();
  }
  await expect(page.getByRole("button", { name: "Exit all in this account" }).first()).toBeVisible();
  await expect(page.getByRole("button", { name: "Flatten…" }).first()).toBeVisible();
});

test.describe("phone", () => {
  test.use({ viewport: { width: 375, height: 800 }, isMobile: true, hasTouch: true });
  test("Open positions on a phone: every exit button is a 44 px touch target, 100 % in the same row", async ({ page }) => {
    const s = await mock(page, [row({ accountId: 21, account: "KOTAK-21", positionId: 210, lots: 5, reasonRequired: true })]);
    await page.goto("/admin/positions");
    await page.getByRole("radio", { name: "LIVE (1)" }).click();
    const buttons = page.getByTestId("quick-exit-210").getByRole("group").getByRole("button");
    await expect(buttons).toHaveCount(4);
    const boxes = await buttons.evaluateAll((els) => els.map((e) => e.getBoundingClientRect()).map((r) => ({ h: r.height, top: r.top })));
    for (const b of boxes) expect(b.h).toBeGreaterThanOrEqual(44);
    expect(new Set(boxes.map((b) => Math.round(b.top))).size).toBe(1);       // one row: 100 % does not wrap away
    const lots = page.getByRole("button", { name: `Exit a number of lots of ${SYMBOL}` });
    expect((await lots.boundingBox())!.height).toBeGreaterThanOrEqual(44);
    await page.getByTestId("quick-exit-210").getByRole("button", { name: /Exit 100 %/ }).tap();
    await expect.poll(() => exits(s).length).toBe(1);
    expect(exits(s)[0].body).toMatchObject({ quantity: null, reason: "exited by the admin" });
  });
});
