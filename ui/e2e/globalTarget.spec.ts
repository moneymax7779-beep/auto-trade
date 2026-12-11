import { expect, type Page, test } from "@playwright/test";

/**
 * The admin's global first target for LIVE accounts (V72; user 6 Dec 2026: "I should be able to set for global for live
 * accounts"): on the exit desk, one % and a reason set it (no typed phrase), Change sends the new %, Turn off sends off;
 * a position's target made from it says "Global admin target". All API answers are mocked: nothing reaches a broker.
 */

const SYMBOL = "NIFTY 24650 CE 18 NOV 26";
const ME = { user: "owner", admin: true, tenants: [{ id: 1, name: "Owner", role: "OWNER", mayAct: true, manages: true, canStop: true }] };
const ACCOUNTS = [{ id: 1, tenantId: 1, name: "ZERODHA-1", broker: "ZERODHA", mode: "LIVE", role: "OWNER", enabled: true,
  allocatedCapital: 100000, riskFile: "x", connection: null, lastTurn: null,
  today: { net: 0, trades: 0, open: 1, liveNet: 0, liveTrades: 0, liveOpen: 1 } }];
const desk = (target: Record<string, unknown> | null) => ({ group: "LIVE", tenantId: 1, tenant: "Owner", accountId: 1,
  account: "ZERODHA-1", mode: "LIVE", accountMode: "LIVE", broker: "ZERODHA", brokerApp: "kite-1", connection: "ACTIVE",
  loggedIn: true, sessionUntil: null, lease: "fresh", positionId: 87, status: "OPEN", strategy: "ma-cross", source: null,
  underlying: "NIFTY", side: "CE", symbol: SYMBOL, lotSize: 65, quantity: 130, lots: 2, entry: 100, opened: "2026-11-18T09:49:00",
  bid: 110, ask: 110.2, quoteAt: null, quoteAgeSec: 1, quoteStale: false, pnl: 1300, premiumAtRisk: 13000, stop: 80,
  stopStatus: "OPEN", consent: { given: true, at: null, by: null }, manualTarget: target });

interface State { global: Record<string, unknown>; posts: { url: string; body: Record<string, unknown> }[] }

async function mock(page: Page): Promise<State> {
  const state: State = { global: { pct: null, on: false, generation: 0, holding: 0, changedNow: 0 }, posts: [] };
  const json = (body: unknown, status = 200) => ({ status, contentType: "application/json", body: JSON.stringify(body) });
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (p === "/api/execution/admin/global-target" && req.method() === "POST") {
      const body = req.postDataJSON() as Record<string, unknown>;
      state.posts.push({ url: p, body });
      const on = body.on !== false;
      state.global = { pct: on ? body.pct : null, on, reason: body.reason, generation: Number(state.global.generation) + 1,
        setBy: "owner", setAt: "2026-12-07T04:00:00Z", holding: on ? 1 : 0, changedNow: 1 };
      return route.fulfill(json(state.global));
    }
    if (p === "/api/execution/admin/global-target") return route.fulfill(json(state.global));
    if (p === "/api/me") return route.fulfill(json({ mode: "none", user: "local-owner", operator: true, logout: false }));
    if (p === "/api/execution/me") return route.fulfill(json(ME));
    if (p === "/api/execution/accounts") return route.fulfill(json(ACCOUNTS));
    if (p === "/api/execution/admin/open-positions") {
      const g = state.global;
      const target = g.on ? { pct: g.pct, price: 100 * (1 + Number(g.pct) / 100), status: "WAITING", byAdmin: true,
        adminReason: g.reason, fromGlobal: true } : null;
      return route.fulfill(json({ at: "2026-12-07T04:00:00", staleQuoteSec: 10, mirrors: [], positions: [desk(target)] }));
    }
    if (p === "/api/sessions/open-positions") return route.fulfill(json([]));
    if (p === "/api/alerts") return route.fulfill(json({ active: [], telegram: true }));
    return route.fulfill({ status: 404, contentType: "text/plain", body: "not mocked" });
  });
  return state;
}

test.use({ viewport: { width: 1536, height: 960 }, isMobile: false, hasTouch: false });
test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });

test("Exit desk: the global LIVE first target is set with a % and a reason, changed and turned off, no typed phrase", async ({ page }) => {
  const state = await mock(page);
  await page.goto("/admin/positions");
  await page.getByRole("radio", { name: "LIVE (1)" }).click();
  const panel = page.getByRole("heading", { name: /Global first target, LIVE accounts/ }).locator("..");
  await expect(page.getByTestId("global-target-state")).toContainText("Off");
  const set = panel.getByRole("button", { name: "Set global target" });
  await expect(set).toBeDisabled();                                         // no % yet
  await panel.getByLabel("Global LIVE target %").fill("20");
  await expect(set).toBeDisabled();                                         // a reason is needed: members are told
  await panel.getByLabel("Reason for the global LIVE target").fill("lock gains on real money");
  await set.click();
  await expect.poll(() => state.posts.length).toBe(1);
  expect(state.posts[0].body).toEqual({ pct: 20, on: true, reason: "lock gains on real money" });
  await expect(page.getByTestId("global-target-state")).toContainText("On: +20 %");
  await expect(page.getByTestId("global-target-state")).toContainText("1 open position on it");
  await expect(panel.getByRole("status")).toContainText("1 position changed now");
  // By contract (the default since 11 Dec 2026): the row carries the target's price; ⋯ opens its full line
  await expect(page.getByTestId("blotter").getByText("target 120.00")).toBeVisible();
  await page.getByRole("button", { name: /^More for / }).click();
  await expect(page.getByText(/Global admin target \+20 % = 120\.00/).first()).toBeVisible();

  await panel.getByLabel("Global LIVE target %").fill("30");
  await panel.getByRole("button", { name: "Change global target" }).click();
  await expect.poll(() => state.posts.length).toBe(2);
  expect(state.posts[1].body).toMatchObject({ pct: 30, on: true });
  await expect(page.getByTestId("global-target-state")).toContainText("On: +30 %");

  await panel.getByRole("button", { name: "Turn off" }).click();
  await expect.poll(() => state.posts.length).toBe(3);
  expect(state.posts[2].body).toMatchObject({ on: false });
  await expect(page.getByTestId("global-target-state")).toContainText("Off");
  await expect(panel.getByRole("button", { name: "Turn off" })).toHaveCount(0);
});
