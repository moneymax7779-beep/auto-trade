import { expect, type Page, test } from "@playwright/test";

// The Accounts page as a desk (2 Dec 2026, user: "build it into the real page"): the head with the worker's health and the
// page's actions, the totals, one table grouped by workspace with filters and a search, the account's own page in a drawer,
// kill switches beside the audit timeline. Stored answers only: nothing reaches a server or a broker.

const acct = (over: Record<string, unknown>) => ({
  tenantId: 1, broker: "PAPER", mode: "PAPER", role: "FOLLOWER_TRADE", enabled: true, allocatedCapital: 500000, riskFile: "x",
  connection: "ACTIVE", paperOf: null, mirrorOf: null, dayRole: null, canary: null,
  lastTurn: { state: "RUNNING", lastRun: "2026-12-02T08:43:05Z", route: "paper fills", lastResult: "nothing new, day net 0", leaseEpoch: 3 },
  today: { net: 0, trades: 0, open: 0, liveNet: 0, liveTrades: 0, liveOpen: 0 }, ...over,
});
const ACCOUNTS = [
  acct({ id: 1, name: "ZERODHA-1", broker: "ZERODHA", mode: "LIVE", allocatedCapital: 1000000, canary: { result: "PASS", at: "09:05", message: "" },
    today: { net: -3150, trades: 2, open: 1, liveNet: -3150, liveTrades: 2, liveOpen: 1 }, lastTurn: { state: "RUNNING",
      lastRun: "2026-12-02T08:43:05Z", route: "Kite MIS", lastResult: "sold 130 NIFTY 25600 PE", leaseEpoch: 3 } }),
  acct({ id: 2, name: "ZERODHA-1 paper", paperOf: 1, today: { net: 1200, trades: 1, open: 0, liveNet: 0, liveTrades: 0, liveOpen: 0 } }),
  acct({ id: 5, name: "PAPER-40", today: { net: 18420, trades: 3, open: 0, liveNet: 0, liveTrades: 0, liveOpen: 0 } }),
  acct({ id: 9, name: "OLD-1", enabled: false, allocatedCapital: 0, today: { net: 0, trades: 0, open: 0, liveNet: 0, liveTrades: 0, liveOpen: 0 } }),
  acct({ id: 20, tenantId: 2, name: "myzerodha", broker: "ZERODHA", mode: "LIVE", connection: "TOKEN_EXPIRED", dayRole: "OTHER", allocatedCapital: 300000,
    lastTurn: { state: "RUNNING", lastRun: "2026-12-02T08:43:05Z", route: "Kite MIS", lastResult: "no session", leaseEpoch: 1 } }),
  // not today's broker: IDLE, so its missing login is no warning
  acct({ id: 21, tenantId: 2, name: "Upstox", broker: "UPSTOX", mode: "LIVE", connection: "PENDING_CONNECT", dayRole: "OTHER", allocatedCapital: 200000,
    lastTurn: { state: "IDLE", lastRun: "2026-12-02T08:43:05Z", route: null, lastResult: "not today's broker", leaseEpoch: 1 } }),
  // disabled: its capital is not LIVE-eligible
  acct({ id: 30, name: "OLD-LIVE", broker: "ZERODHA", mode: "LIVE", enabled: false, allocatedCapital: 9900000, connection: null }),
];
const OWNER = { id: 1, name: "Owner", role: "OWNER", mayAct: true, manages: true, canStop: true, follows: ["LIVE-SET"] };
const MEMBER = { id: 2, name: "Family member", role: "SUPPORT", mayAct: false, manages: false, canStop: true, control: "DAILY_SWITCH", follows: ["LIVE-SET"] };
const DETAILS = (id: number) => {
  const a = ACCOUNTS.find((x) => x.id === id)!;
  return { id, name: a.name, broker: a.broker, mode: a.mode, enabled: a.enabled, allocatedCapital: a.allocatedCapital, equityMode: "FIXED",
    equityFrom: "2026-12-01", riskFile: "follower-risk.v23", sizeStepPct: 100, clientId: null, credentialProfile: null, dailyLossLimit: null,
    connection: a.connection, session: null, strategies: [], today: { open: 0, closed: 0, net: 0 }, underlyings: null, setIndices: ["NIFTY"] };
};
const AUDIT = [
  { id: 3, tenant_id: 2, broker_account_id: 20, actor: "owner", action: "KILL_ACCOUNT", detail: '{"reason":"no login"}', at: "2026-12-02T04:00:00Z" },
  { id: 2, tenant_id: 1, broker_account_id: 1, actor: "system", action: "POSITION_EXIT", detail: '{"symbol":"NIFTY 25600 PE"}', at: "2026-12-02T03:50:00Z" },
];

async function accounts(page: Page, me: Record<string, unknown> = { user: "owner", admin: true, tenants: [OWNER, MEMBER] }) {
  const errors: string[] = [];
  const posts: { url: string; body: unknown }[] = [];
  page.on("pageerror", (e) => errors.push(e.message));
  const json = (body: unknown) => ({ status: 200, contentType: "application/json", body: JSON.stringify(body) });
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (req.method() === "POST") {
      posts.push({ url: p, body: req.postDataJSON() });
      if (p.endsWith("/flatten")) return route.fulfill(json({ account: "ZERODHA-1", result: ["sold 130 NIFTY 25600 PE at 141.60"] }));
      if (p === "/api/execution/kill-switches") return route.fulfill(json({ id: 8 }));
      return route.fulfill(json({}));
    }
    if (p === "/api/me") return route.fulfill(json({ mode: "none", user: "local-owner", operator: true }));
    if (p === "/api/execution/me") return route.fulfill(json(me));
    if (p === "/api/execution/accounts") return route.fulfill(json(ACCOUNTS));
    if (p === "/api/execution/status") return route.fulfill(json({ worker: "exec-1", copyGroup: "*", day: "2026-12-02", lastTick: "2026-12-02T08:43:05Z", stale: false, accounts: [] }));
    if (p === "/api/execution/kill-switches") return route.fulfill(json([{ id: 7, tenantId: 2, scope: "ACCOUNT", accountId: 20, strategyId: null,
      instrumentKey: null, reason: "no login", engagedBy: "owner", engagedAt: "2026-12-02T04:00:00Z" }]));
    if (p === "/api/execution/audit") return route.fulfill(json(AUDIT));
    if (p === "/api/execution/live-strategies") return route.fulfill(json({ available: ["ma-cross"], running: ["ma-cross"], global: null, off: [], accounts: [], canEdit: true }));
    const d = p.match(/^\/api\/execution\/accounts\/(\d+)\/details$/);
    if (d) return route.fulfill(json(DETAILS(Number(d[1]))));
    if (/\/api\/execution\/accounts\/\d+\/(positions|ledger)$/.test(p)) return route.fulfill(json([]));
    if (/\/api\/execution\/accounts\/\d+\/live-strategies$/.test(p)) return route.fulfill(json({ id: 1, account: "x", riskFile: "x", available: [], defaults: [], chosen: null }));
    if (p === "/api/status") return route.fulfill(json({ status: "IDLE" }));
    if (p === "/api/alerts") return route.fulfill(json({ active: [] }));
    return route.fulfill(json([]));
  });
  return { errors, posts };
}

test.describe("desktop", () => {
  test.use({ viewport: { width: 1536, height: 960 }, isMobile: false, hasTouch: false });
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });

  test("the head, the totals, the table's filters and search", async ({ page }) => {
    const { errors } = await accounts(page);
    await page.goto("/accounts");
    await expect(page.getByRole("heading", { name: "Accounts", level: 1 })).toBeVisible();
    // ZERODHA-1 only: myzerodha may go LIVE but is not today's broker
    await expect(page.getByText("7 accounts in 2 workspaces · 1 LIVE today")).toBeVisible();
    const worker = page.getByRole("status", { name: "Execution worker" });
    await expect(worker).toContainText("exec-1");
    await expect(worker).toContainText("ticking");
    const actions = page.getByRole("navigation", { name: "Accounts actions" });
    for (const b of ["Strategies · all accounts", "Audit log", "+ Add account", "Flatten all…"]) await expect(actions.getByRole("button", { name: b })).toBeVisible();

    const totals = page.getByRole("region", { name: "Account totals" });
    await expect(totals).toContainText("Real money today");
    await expect(totals).toContainText("−₹3,150");                         // ZERODHA-1's LIVE book
    await expect(totals).toContainText("+₹19,620");                        // paper: 1,200 twin + 18,420 PAPER-40
    await expect(totals).toContainText("1 / 3");                          // brokers logged in: ZERODHA-1 yes, myzerodha and Upstox no
    await expect(totals).toContainText("1 not needed today");             // Upstox is not today's broker
    await expect(totals).toContainText("₹15,00,000");                     // LIVE-eligible: 10 L + 3 L + 2 L, not the disabled 99 L
    // one account: myzerodha, login expired and entries stopped (its engine is RUNNING, not IDLE, so it needs the login)
    const attention = totals.getByRole("button", { name: /Needs attention/ });
    await expect(attention).toContainText("myzerodha: login expired · myzerodha: entries stopped");
    await expect(attention.locator(".num")).toHaveText("1");

    const table = page.locator("#acc-table");
    await expect(table.getByText("ZERODHA-1", { exact: true })).toBeVisible();
    await expect(table.getByText("OLD-1")).toHaveCount(0);                 // disabled: hidden until asked for
    await table.getByRole("button", { name: "Real money", exact: true }).click();
    await expect(table.getByText("PAPER-40")).toHaveCount(0);
    await expect(table.getByText("myzerodha", { exact: true })).toBeVisible();
    await totals.getByRole("button", { name: /Needs attention/ }).click();
    await expect(table.getByRole("button", { name: "Needs attention · 1" })).toHaveAttribute("aria-pressed", "true");
    await expect(table.getByText("ZERODHA-1", { exact: true })).toHaveCount(0);
    await expect(table.getByText("myzerodha", { exact: true })).toBeVisible();
    await table.getByRole("button", { name: "All", exact: true }).click();
    await table.getByRole("searchbox", { name: "Search accounts" }).fill("paper-4");
    await expect(table.getByText("PAPER-40")).toBeVisible();
    await expect(table.getByText("ZERODHA-1", { exact: true })).toHaveCount(0);
    await expect(table).toContainText("1 of 7 shown");
    await table.getByRole("searchbox", { name: "Search accounts" }).fill("");
    await table.getByLabel(/show disabled/).check();
    await expect(table.getByText("OLD-1")).toBeVisible();
    const old = table.locator("tr", { hasText: "OLD-LIVE" });
    await expect(old).toContainText("NOT CONNECTED");                     // no session ever: not "?"
    await expect(old.getByRole("link", { name: "Log in to Kite" })).toHaveCount(0);   // disabled: no login to offer

    // the audit log last, as wide as the accounts table (user 2 Dec 2026: "move Audit log to the end")
    const box = (id: string) => page.locator(`#${id}`).boundingBox().then((b) => b!);
    const [t, f, add, log] = await Promise.all(["acc-table", "acc-flatten", "acc-add", "acc-audit"].map(box));
    expect(t.y < f.y && f.y < add.y && add.y < log.y).toBe(true);
    expect(Math.abs(log.width - t.width)).toBeLessThan(2);
    // the audit log as a timeline
    const audit = page.getByRole("list", { name: "Audit log" });
    await expect(audit).toContainText("Entries stopped");
    await expect(audit).toContainText("myzerodha");
    await page.screenshot({ path: "e2e-out/accounts_desktop.png", fullPage: true });
    expect(errors).toEqual([]);
  });

  test("a row opens the account in a drawer; Flatten… arms there and sends one flatten for that account", async ({ page }) => {
    const { errors, posts } = await accounts(page);
    await page.goto("/accounts");
    const table = page.locator("#acc-table");
    await table.getByText("PAPER-40").click();
    const drawer = page.getByRole("dialog", { name: "PAPER-40 details" });
    await expect(drawer).toBeVisible();
    await expect(drawer.getByText("Account PAPER-40")).toBeVisible();
    // Escape in a settings field leaves the field and keeps the unsaved form; a second Escape closes the drawer
    await drawer.locator("input").first().focus();
    await page.keyboard.press("Escape");
    await expect(drawer).toBeVisible();
    await page.keyboard.press("Escape");
    await expect(drawer).toHaveCount(0);

    const row = table.locator("tr", { hasText: "ZERODHA-1 paper" });
    await table.locator("tr", { has: page.getByText("ZERODHA-1", { exact: true }) }).getByRole("button", { name: "Flatten…" }).click();
    const z = page.getByRole("dialog", { name: "ZERODHA-1 details" });
    const flatten = z.getByRole("region", { name: "Flatten ZERODHA-1" });
    await expect(flatten).toBeVisible();
    await flatten.getByPlaceholder(/reason/).fill("test");                 // the admin says why
    await flatten.getByRole("button", { name: "Flatten ZERODHA-1" }).click();
    await page.waitForTimeout(700);                                       // Confirm takes clicks only after 600 ms
    await flatten.getByRole("button", { name: "Confirm: Flatten ZERODHA-1" }).click();
    await expect.poll(() => posts.map((x) => x.url)).toEqual(["/api/execution/accounts/1/flatten"]);
    expect(posts[0].body).toEqual({ confirm: "FLATTEN", reason: "test" });
    // the result shows in the drawer, not behind it, and in words (not the worker's JSON)
    await expect(z.getByRole("status")).toHaveText(/ZERODHA-1 flattened: sold 130 NIFTY 25600 PE at 141\.60/);
    await expect(z.getByRole("status")).not.toContainText("{");
    await expect(row).toBeVisible();
    expect(errors).toEqual([]);
  });

  test("Kill asks for its reason in the drawer and stops that account's entries", async ({ page }) => {
    const { errors, posts } = await accounts(page);
    let prompted = false;
    page.on("dialog", (d) => { prompted = true; void d.dismiss(); });
    await page.goto("/accounts");
    const table = page.locator("#acc-table");
    await table.locator("tr", { hasText: "PAPER-40" }).getByRole("button", { name: "Kill" }).click();
    const stop = page.getByRole("dialog", { name: "PAPER-40 details" }).getByRole("region", { name: "Stop entries on PAPER-40" });
    const go = stop.getByRole("button", { name: "Stop entries on PAPER-40" });
    await expect(go).toBeDisabled();                                        // no reason, no stop (the server refuses a blank one)
    await stop.getByLabel("Reason").fill("testing");
    await go.click();
    await expect.poll(() => posts).toEqual([{ url: "/api/execution/kill-switches", body: { scope: "ACCOUNT", accountId: 5, reason: "testing" } }]);
    await expect(page.getByRole("dialog").getByRole("status")).toHaveText(/^PAPER-40: entries stopped/);
    await expect(page.getByRole("dialog").getByRole("status")).not.toContainText("{");
    expect(prompted).toBe(false);                                           // no browser prompt
    expect(errors).toEqual([]);
  });

  test("closing the drawer with unsaved settings asks first", async ({ page }) => {
    const { errors } = await accounts(page);
    await page.goto("/accounts");
    await page.locator("#acc-table").getByText("PAPER-40").click();
    const drawer = page.getByRole("dialog", { name: "PAPER-40 details" });
    const allocation = drawer.getByLabel("Allocation (₹)");
    await allocation.fill("600000");
    const asked: string[] = [];
    page.once("dialog", (d) => { asked.push(d.message()); void d.dismiss(); });
    await page.mouse.click(10, 500);                                        // the backdrop
    await expect(drawer).toBeVisible();                                     // kept: the edit is still there
    await expect(allocation).toHaveValue("600000");
    expect(asked[0]).toContain("not saved");
    page.once("dialog", (d) => { void d.accept(); });
    await drawer.getByRole("button", { name: "Close" }).click();
    await expect(drawer).toHaveCount(0);
    // unchanged settings close without asking
    await page.locator("#acc-table").getByText("PAPER-40").click();
    let again = false;
    page.once("dialog", (d) => { again = true; void d.dismiss(); });
    await page.keyboard.press("Escape");
    await expect(page.getByRole("dialog", { name: "PAPER-40 details" })).toHaveCount(0);
    expect(again).toBe(false);
    expect(errors).toEqual([]);
  });

  test("+ Add account opens the form", async ({ page }) => {
    const { errors } = await accounts(page);
    await page.goto("/accounts");
    const panel = page.locator("#acc-add");
    await expect(panel.getByRole("button", { name: "Add account…" })).toBeVisible();
    await page.getByRole("navigation", { name: "Accounts actions" }).getByRole("button", { name: "+ Add account" }).click();
    await expect(panel.getByRole("button", { name: "Close" })).toBeVisible();
    expect(errors).toEqual([]);
  });

  test("a viewer reads their accounts: no actions, no engine internals, their history", async ({ page }) => {
    const viewer = { id: 2, name: "Family member", role: "VIEWER", mayAct: false, manages: false, canStop: false, control: "DAILY_SWITCH", follows: ["LIVE-SET"] };
    const { errors } = await accounts(page, { user: "m", admin: false, tenants: [viewer] });
    await page.goto("/accounts");
    await expect(page.getByRole("heading", { name: "Your accounts", level: 1 })).toBeVisible();
    await expect(page.getByText("READ-ONLY")).toBeVisible();
    await expect(page.getByRole("navigation", { name: "Accounts actions" })).toHaveCount(0);
    await expect(page.getByRole("columnheader", { name: "Engine · last result" })).toHaveCount(0);
    await expect(page.getByRole("button", { name: "Kill" })).toHaveCount(0);
    await expect(page.getByRole("button", { name: "Flatten…" })).toHaveCount(0);
    await expect(page.getByRole("button", { name: "Details" }).first()).toBeVisible();
    await expect(page.getByRole("list", { name: "Account history" })).toBeVisible();
    expect(errors).toEqual([]);
  });
});

test("phone: the accounts are cards and nothing is wider than the phone", async ({ page }, info) => {
  test.skip(info.project.name !== "small-375", "one phone is enough");
  const { errors } = await accounts(page);
  await page.goto("/accounts");
  await expect(page.getByRole("region", { name: "Account totals" })).toContainText("Real money today");
  // cards, not a table that scrolls sideways
  const cards = page.getByRole("list", { name: "Accounts" });
  await expect(cards.getByRole("listitem", { name: "ZERODHA-1", exact: true })).toContainText("−₹3,150");
  await expect(cards.getByRole("listitem", { name: "myzerodha" })).toContainText("LOGIN EXPIRED");
  await expect(page.locator("#acc-table table")).toHaveCount(0);
  const width = page.viewportSize()!.width;
  const outside = await page.evaluate((w) => [...document.querySelectorAll<HTMLElement>("main *")]
    .filter((e) => e.getBoundingClientRect().width > 0 && e.getBoundingClientRect().right > w + 1)
    .filter((e) => ![...document.querySelectorAll<HTMLElement>("*")].some((p) => p !== e && p.contains(e)
      && getComputedStyle(p).overflowX !== "visible" && p.getBoundingClientRect().right <= w + 1))
    .slice(0, 5).map((e) => `${e.tagName.toLowerCase()} "${(e.textContent ?? "").slice(0, 30)}" right=${Math.round(e.getBoundingClientRect().right)}`), width);
  expect(outside).toEqual([]);
  await cards.getByRole("listitem", { name: "PAPER-40" }).click();
  const drawer = page.getByRole("dialog", { name: "PAPER-40 details" });
  await expect(drawer).toBeVisible();
  expect(Math.round((await drawer.boundingBox())!.width)).toBeLessThanOrEqual(width);
  await page.screenshot({ path: "e2e-out/accounts_phone.png", fullPage: true });
  expect(errors).toEqual([]);
});
