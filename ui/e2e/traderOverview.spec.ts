import { expect, type Page, test } from "@playwright/test";

// The trader's Overview (user 10 Dec 2026): a member's own accounts, LIVE first; the day's money, the worst case against the
// loss limit, today's trades (strategies' and the trader's own apart), signals vs what the trader did, and the last days.
// Stored API answers only: nothing reaches a broker or the server.
const ME = { user: "ravi", admin: false, tenants: [{ id: 7, name: "family-ravi", role: "TRADER", mayAct: true,
  manages: false, canStop: true, control: "OWN_MODE" }] };

const open = { id: 901, strategy: "manual", underlying: "NIFTY", side: "CE", symbol: "NIFTY 25600 CE 16 DEC 26", lotSize: 65,
  entry: 100, opened: "2026-12-10T10:20:00", quantity: 65, status: "OPEN", bid: 110, best: 112, stop: 75,
  stopStatus: "OPEN", stopWorking: true, pnl: 650, pnlPct: 10, atRisk: 2275, atStop: -1625, exitable: true, yours: true };
const closed = (over: Record<string, unknown>) => ({ id: 800, strategy: "oi-burst-cross", underlying: "NIFTY", side: "CE",
  symbol: "NIFTY 25550 CE 16 DEC 26", lotSize: 65, entry: 101, opened: "2026-12-10T09:31:00", quantity: 65, exit: 115,
  exitReason: "EXIT", closed: "2026-12-10T09:40:00", gross: 910, charges: 50, net: 860, pct: 13.9, yours: false, ...over });

const LIVE_ACCOUNT = {
  id: 41, name: "Ravi Zerodha", broker: "ZERODHA", mode: "LIVE", enabled: true, mirror: false, capital: 200000,
  lossLimit: 10000, lossLimitFrom: "account", limitSellsOpen: true, funds: { available: 123456, at: "2026-12-10T10:29:00" },
  books: [{ mode: "LIVE", realised: 360, bookedOnOpen: 0, openPnl: 650, worstCase: -1265, open: [open],
    closed: [closed({}), closed({ id: 801, strategy: "manual", symbol: "NIFTY 25600 CE 16 DEC 26", entry: 100, exit: 93.85,
      closed: "2026-12-10T10:05:00", gross: -400, charges: 100, net: -500, yours: true })], botNet: 860, handNet: -500 }],
  killSwitches: [], canExit: true, reasonRequired: false,
  today: { realised: 360, bookedOnOpen: 0, open: 650, net: 1010, worstCase: -1265, room: 8735, unprotected: 0, unpriced: 0 },
  signals: [
    { intentId: 1, at: "2026-12-10T09:30:05", strategy: "oi-burst-cross", underlying: "NIFTY", side: "CE",
      symbol: "NIFTY 25550 CE 16 DEC 26", mode: "LIVE", outcome: "TAKEN", signalEntry: 100, signalExit: 130,
      signalExitAt: "2026-12-10T10:20:00", signalPoints: 30, signalPerLot: 1950, positionId: 800, quantity: 65, entry: 101,
      exit: 115, open: false, yourNet: 860, yourGross: 910, signalAtYourSize: 1950, difference: -1040 },
    { intentId: 2, at: "2026-12-10T09:35:00", strategy: "wall-break-rider", underlying: "NIFTY", side: "PE",
      symbol: "NIFTY 25500 PE 16 DEC 26", mode: "LIVE", outcome: "REFUSED", signalEntry: 80, signalExit: 70,
      signalExitAt: "2026-12-10T10:00:00", signalPoints: -10, signalPerLot: -650, code: "DAILY_LOSS",
      reason: "daily loss limit 10000 reached" },
  ],
  history: [{ day: "2026-12-07", live: 1240, liveTrades: 1 }, { day: "2026-12-08", live: -2300, liveTrades: 3 },
    { day: "2026-12-10", live: 360, liveTrades: 2 }],
};
const PAPER_ACCOUNT = {
  id: 42, name: "Ravi paper", broker: "PAPER", mode: "PAPER", enabled: true, mirror: false, capital: 100000,
  lossLimit: 22000, lossLimitFrom: "22 % of capital",
  books: [{ mode: "PAPER", realised: 0, bookedOnOpen: 0, openPnl: 0, worstCase: 0, open: [], closed: [], botNet: 0, handNet: 0 }],
  killSwitches: [{ id: 5, text: "daily loss limit 22000 reached", releasable: true }], canExit: true, reasonRequired: false,
  today: { realised: 0, bookedOnOpen: 0, open: 0, net: 0, worstCase: 0, room: 22000, unprotected: 0, unpriced: 0 },
  signals: [], history: [],
};

async function mock(page: Page, accounts: unknown[], workspaces: unknown[] = []) {
  const json = (body: unknown) => ({ status: 200, contentType: "application/json", body: JSON.stringify(body) });
  const reads: string[] = [];
  await page.route("**/api/**", async (route) => {
    const p = new URL(route.request().url()).pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (p === "/api/me") return route.fulfill(json({ mode: "oidc", user: "ravi", operator: false, logout: true }));
    if (p === "/api/execution/me") return route.fulfill(json(ME));
    if (p === "/api/execution/overview") {
      reads.push(new URL(route.request().url()).search);
      return route.fulfill(json({ day: "2026-12-10", days: 30, workspaces, accounts }));
    }
    return route.fulfill(json([]));
  });
  return reads;
}

test.describe("desktop", () => {
  test.use({ viewport: { width: 1280, height: 900 }, isMobile: false, hasTouch: false });

  test("a trader lands on their Overview: money, risk, trades, signals vs you, history", async ({ page }) => {
    const errors: string[] = [];
    page.on("pageerror", (e) => errors.push(e.message));
    const reads = await mock(page, [LIVE_ACCOUNT, PAPER_ACCOUNT]);
    await page.goto("/");
    await expect(page).toHaveURL(/\/overview$/);
    await expect(page.locator("header nav").getByRole("link", { name: "Overview", exact: true })).toBeVisible();
    await expect.poll(() => reads[0]).toContain("days=30");

    const live = page.getByRole("region", { name: "Account Ravi Zerodha" });
    await expect(live).toContainText("LIVE");
    await expect(live.getByText("If every stop hits")).toBeVisible();
    await expect(live).toContainText("−₹1,265");
    await expect(live).toContainText("₹8,735");                         // room left
    await expect(live).toContainText("₹1,23,456");                      // broker free funds
    await expect(live).toContainText("At the loss limit new entries stop and the open positions are sold.");
    // today's trades: the strategies' and the trader's own apart
    await expect(live).toContainText("strategies +₹860");
    await expect(live).toContainText("your own trades −₹500");
    // the open position with its exit buttons
    await expect(live.getByRole("button", { name: /^Exit 100 % of/ })).toBeVisible();
    // signals vs you: the hand exit left ₹1,040 against the signal; the refusal says why and what the signal did
    await expect(live).toContainText("your closed trades vs the signals' own exits: −₹1,040");
    await expect(live).toContainText("refused");
    await expect(live).toContainText("daily loss limit 10000 reached");
    await expect(live).toContainText("−₹650 a lot");
    // history strip: the day on hover
    await expect(live.getByRole("img", { name: /LIVE net per day/ })).toBeVisible();
    await live.getByText("days", { exact: true }).click();
    await expect(live).toContainText("2026-12-08");

    // the PAPER account: after the LIVE one, its kill switch said
    const paper = page.getByRole("region", { name: "Account Ravi paper" });
    await expect(paper.getByRole("alert")).toContainText("daily loss limit 22000 reached");
    await expect(paper).toContainText("No strategy signal reached this account today.");
    const order = await page.locator("[data-testid^=account-]").evaluateAll((els) => els.map((e) => e.getAttribute("data-testid")));
    expect(order).toEqual(["account-41", "account-42"]);
    await page.screenshot({ path: "e2e-out/trader_overview.png", fullPage: true });
    expect(errors).toEqual([]);
  });

  test("exits only where they can sell; the admin's exit carries a reason; the workspace limit; an unread account", async ({ page }) => {
    const errors: string[] = [];
    page.on("pageerror", (e) => errors.push(e.message));
    const sold = { ...open, id: 902, symbol: "NIFTY 25650 CE 16 DEC 26", notAtBroker: { from: "2026-12-10T10:40:00",
      to: "2026-12-10T10:41:00", bidLow: 90, bidHigh: 95, bidFirst: 94 } };
    const paperOnLive = { ...open, id: 903, strategy: "wall-break-rider", symbol: "NIFTY 25700 CE 16 DEC 26", stop: null,
      stopWorking: false, atStop: -3250, exitable: false, yours: false };
    const admin = { ...LIVE_ACCOUNT, workspace: "family-ravi", reasonRequired: true,
      books: [{ ...LIVE_ACCOUNT.books[0], open: [open, sold] },
        { mode: "PAPER", realised: 0, bookedOnOpen: 0, openPnl: 325, worstCase: -3250, open: [paperOnLive], closed: [],
          botNet: 0, handNet: 0 }],
      signals: [{ ...LIVE_ACCOUNT.signals[1], intentId: 3, outcome: "UNKNOWN", code: "RECONCILIATION_REQUIRED",
        reason: "broker answer lost" }] };
    const broken = { id: 77, name: "Broken one", broker: "KOTAK_NEO", mode: "LIVE",
      error: "could not be read just now; it is tried again on the next refresh" };
    await mock(page, [admin, broken], [{ tenantId: 7, name: "family-ravi", lossLimit: 5000, liveDay: -750,
      worstCase: -4200, room: 800 }]);
    await page.goto("/overview");
    const card = page.getByRole("region", { name: "Account Ravi Zerodha" });
    await expect(card).toContainText("family-ravi");
    // the open one: buttons, and the admin's exit says why without typing
    await expect(card.getByRole("button", { name: /^Exit 100 % of NIFTY 25600/ })).toBeVisible();
    await expect(card.getByLabel("Reason for this exit (optional)").filter({ visible: true })).toHaveAttribute("placeholder", /exited by the admin/);
    // sold by hand outside the app: no sale, booked on Today
    await expect(card.getByRole("button", { name: /^Exit 100 % of NIFTY 25650/ })).toHaveCount(0);
    await expect(card).toContainText("Not at the broker (sold outside the app): book it on");
    // a PAPER entry while the account trades LIVE: its exit is refused there, so no buttons
    await expect(card.getByRole("button", { name: /^Exit 100 % of NIFTY 25700/ })).toHaveCount(0);
    await expect(card).toContainText("A PAPER entry while the account trades LIVE: exit it on");
    await expect(card).toContainText("unknown");
    await expect(card).toContainText("broker answer lost");
    // the workspace's own LIVE limit, room under a quarter of it
    const limit = page.getByRole("region", { name: "Workspace limit family-ravi" });
    await expect(limit).toContainText("Your LIVE loss limit, all brokers");
    await expect(limit).toContainText("₹800");
    // an account that could not be read says so; the others show
    await expect(page.getByRole("region", { name: "Account Broken one" })).toContainText("could not be read just now");
    await page.screenshot({ path: "e2e-out/trader_overview_admin.png", fullPage: true });
    expect(errors).toEqual([]);
  });

  test("no account yet: says how to start", async ({ page }) => {
    await mock(page, []);
    await page.goto("/overview");
    await expect(page.getByText("No trading account yet.")).toBeVisible();
    await expect(page.getByRole("link", { name: "Add a broker" })).toHaveAttribute("href", "/brokers");
  });
});

test("phone: the Overview fits the screen", async ({ page }) => {
  await mock(page, [LIVE_ACCOUNT, PAPER_ACCOUNT]);
  await page.goto("/overview");
  await expect(page.getByRole("region", { name: "Account Ravi Zerodha" })).toBeVisible();
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - window.innerWidth);
  expect(overflow).toBeLessThanOrEqual(1);
  await page.screenshot({ path: "e2e-out/trader_overview_phone.png", fullPage: true });
});
