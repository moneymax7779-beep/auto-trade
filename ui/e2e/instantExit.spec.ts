import { expect, type Page, test } from "@playwright/test";

// One-click percentage exits (user 6 Dec 2026: "In open positions, the exit has to be in percentages for quick exit ... the
// exit button should immediately trigger the broker exit. So today still observed on Friday that it is very slow"). Each
// of 25 / 50 / 75 / 100 % sells on the click: no sheet, no preview, no arm delay, no typed word; one key per click; the
// button shows the broker's acceptance (SENT) the moment the server answers, then the fill. Stored API answers only:
// nothing reaches a broker.

const SYMBOL = "NIFTY 24650 CE 18 NOV 26";
const ACCOUNTS = [
  { id: 1, tenantId: 1, name: "ZERODHA-1", broker: "ZERODHA", mode: "LIVE", role: "OWNER", enabled: true, allocatedCapital: 100000,
    riskFile: "x", connection: null, lastTurn: null, today: { net: 0, trades: 0, open: 1, liveNet: 0, liveTrades: 0, liveOpen: 1 } },
  { id: 21, tenantId: 2, name: "KOTAK-21", broker: "KOTAK", mode: "LIVE", role: "OWNER", enabled: true, allocatedCapital: 100000,
    riskFile: "x", connection: null, lastTurn: null, today: { net: 0, trades: 0, open: 1, liveNet: 0, liveTrades: 0, liveOpen: 1 } },
];
const ME = { user: "owner", admin: true, tenants: [
  { id: 1, name: "Owner", role: "OWNER", mayAct: true, manages: true, canStop: true },
  { id: 2, name: "Member", role: "OWNER", mayAct: true, manages: true, canStop: true }] };
const SUMMARY = { openPnl: 0, atRisk: 0, realisedToday: 0, sinceLiveNet: 0, sinceLiveTrades: 0, sinceLiveFrom: null };
const open = (id: number, quantity: number) => ({ id, strategy: "ma-cross", underlying: "NIFTY", side: "CE", symbol: SYMBOL,
  lotSize: 65, entry: 147.25, opened: "2026-11-18T09:49:00", quantity, status: "OPEN", bid: 141.6, best: 152, stop: 118,
  stopStatus: "OPEN", stopWorking: true, pnl: -2203.5 });

interface Post { url: string; body: Record<string, unknown>; at: number }
interface State { posts: Post[]; gets: string[]; fail21?: number; ackMs: number; queued?: boolean }

async function mock(page: Page, init: Partial<State> = {}): Promise<State> {
  const s: State = { posts: [], gets: [], ackMs: 0, ...init };
  const json = (body: unknown, status = 200) => ({ status, contentType: "application/json", body: JSON.stringify(body) });
  const sold = (pid: number) => s.posts.some((x) => x.url.includes(`/positions/${pid}/exit`) && x.body.quantity == null);
  const book = (account: string, pos: ReturnType<typeof open>, reasonRequired: boolean) => ({ account, mode: "LIVE", canAct: true,
    canStop: true, killSwitches: [], reasonRequired, bookMode: "LIVE", squareOff: "15:20", summary: SUMMARY, closed: [],
    open: sold(pos.id) ? [] : [pos] });
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (req.method() === "POST") {
      s.posts.push({ url: p, body: req.postDataJSON(), at: Date.now() });
      if (p === "/api/execution/accounts/21/positions/210/exit" && s.fail21) {
        return route.fulfill({ status: s.fail21, contentType: "text/plain", body: s.fail21 === 409 ? "refused" : "bad gateway" });
      }
      const m = /\/accounts\/(\d+)\/positions\/(\d+)\/exit$/.exec(p);
      if (m) {
        if (s.ackMs > 0) await new Promise((r) => setTimeout(r, s.ackMs));
        if (s.queued) {                                    // the account's lane is busy: the server answers QUEUED
          return route.fulfill(json({ account: "ZERODHA-1", state: "QUEUED", exitId: `q-${m[2]}`,
            result: ["queued: waiting for ZERODHA-1's lane; it sells when it gets it (nothing is sent twice)"], tookMs: 30000 }));
        }
        const qty = (req.postDataJSON() as { quantity: number | null }).quantity ?? (m[2] === "87" ? 390 : 130);
        return route.fulfill(json({ account: m[1] === "1" ? "ZERODHA-1" : "KOTAK-21", state: "SENT", exitId: `x-${m[2]}-${qty}`,
          result: [`NIFTY 24650 CE: sell ${qty} sent to the broker at limit 140.15 (order F${m[2]}X1)`], tookMs: 180 }));
      }
      return route.fulfill(json({}));
    }
    s.gets.push(p);
    if (p.startsWith("/api/execution/exits/q-")) {
      return route.fulfill(json({ exitId: p.slice(21), state: "QUEUED", result: ["queued"] }));   // never ends
    }
    const x = /^\/api\/execution\/exits\/x-(\d+)-(\d+)$/.exec(p);
    if (x) return route.fulfill(json({ exitId: p.slice(21), state: "DONE", result: [`NIFTY 24650 CE: ${x[2]} sold at 140.40`] }));
    if (p === "/api/me") return route.fulfill(json({ mode: "none", user: "local-owner", operator: true, logout: false }));
    if (p === "/api/execution/me") return route.fulfill(json(ME));
    if (p === "/api/execution/accounts") return route.fulfill(json(ACCOUNTS));
    if (p === "/api/status") return route.fulfill(json({ status: "RUNNING", feed: "LIVE", feedLagSeconds: 2, account: "PAPER-1",
      dayPnl: 0, strategy: {} }));
    if (p === "/api/execution/accounts/1/live-book") return route.fulfill(json(book("ZERODHA-1", open(87, 390), false)));
    if (p === "/api/execution/accounts/21/live-book") return route.fulfill(json(book("KOTAK-21", open(210, 130), true)));
    if (p === "/api/alerts") return route.fulfill(json({ active: [], telegram: true }));
    return route.fulfill({ status: 404, contentType: "text/plain", body: "not mocked" });
  });
  return s;
}

const exits = (s: State) => s.posts.filter((x) => x.url.endsWith("/exit"));

/**
 * The Overview's open positions are one row per contract since 11 Dec 2026 (both accounts hold this one): ▸ shows each
 * account's row with its own buttons; a row's answer is one word, the full text is in the page's exit log.
 */
async function accountRows(page: Page) {
  await page.getByRole("button", { name: "Show the 2 accounts holding NIFTY 24650 CE" }).click();
}
const logLine = (page: Page, re: RegExp) => page.getByTestId("exit-log").getByRole("listitem").filter({ hasText: re });

/** The browser's own time of the next click or tap (Playwright's actionability waits before it are not the app's). */
async function clickClock(page: Page) {
  await page.evaluate(() => {
    const w = window as unknown as { __clickAt?: number };
    w.__clickAt = undefined;
    const mark = () => { w.__clickAt ??= Date.now(); };
    document.addEventListener("pointerdown", mark, { capture: true, once: true });
    document.addEventListener("click", mark, { capture: true, once: true });
  });
  return async () => page.evaluate(() => (window as unknown as { __clickAt?: number }).__clickAt ?? Number.NaN);
}

test.describe("desktop", () => {
  test.use({ viewport: { width: 1536, height: 960 }, isMobile: false, hasTouch: false });
  test.beforeEach(({}, info) => { test.skip(info.project.name !== "small-375", "desktop checks run once"); });

  test("a position row's % buttons sell on the click, whole lots, no sheet and no preview", async ({ page }) => {
    const s = await mock(page);
    await page.goto("/live");
    await accountRows(page);
    const row = page.getByTestId("quick-exit-87");
    // 6 lots: 25 % = 1, 50 % = 3, 75 % = 4, 100 % = all
    for (const [pct, lots] of [[25, "1 lot"], [50, "3 lots"], [75, "4 lots"]] as const) {
      await expect(row.getByRole("button", { name: `Exit ${pct} % of NIFTY 24650 CE now (${lots})` })).toBeVisible();
    }
    await expect(row.getByRole("button", { name: "Exit 100 % of NIFTY 24650 CE now (all 6 lots)" })).toBeVisible();
    await page.screenshot({ path: "e2e-out/instant-exit-row.png" });

    const clickedAt = await clickClock(page);
    await row.getByRole("button", { name: /^Exit 50 %/ }).click();
    await expect.poll(() => exits(s).length).toBe(1);
    const clicked = await clickedAt();
    // no built-in wait between the click and the request that sends the sale (the old sheet waited for a preview, then a
    // second click; the phone sheet armed after 600 ms)
    expect(exits(s)[0].at - clicked).toBeLessThan(250);
    expect(exits(s)[0]).toMatchObject({ url: "/api/execution/accounts/1/positions/87/exit",
      body: { confirm: "EXIT", quantity: 195, reason: null } });
    expect(String(exits(s)[0].body.key)).toMatch(/.{8,}/);
    expect(s.gets.filter((g) => g.endsWith("/exit-preview"))).toEqual([]);        // nothing asked before the sale
    await expect(row.getByRole("status")).toHaveText(/sent ✓|done ✓/);           // from the server's ack
    await expect(row.getByRole("status")).toHaveText("done ✓");                   // then the fill
    await expect(logLine(page, /ZERODHA-1/)).toContainText("195 sold at 140.40");
    await page.screenshot({ path: "e2e-out/instant-exit-sent.png" });

    await row.getByRole("button", { name: /^Exit 25 %/ }).click();               // a second click: a new sale, a new key
    await expect.poll(() => exits(s).length).toBe(2);
    expect(exits(s)[1].body).toMatchObject({ quantity: 65 });
    expect(exits(s)[1].body.key).not.toEqual(exits(s)[0].body.key);
    expect(s.posts.filter((x) => x.url.includes("kill"))).toHaveLength(0);       // never a kill switch
  });

  test("a queued exit with no end says to check the position, after the lane's longest wait, not before", async ({ page }) => {
    await page.clock.install();
    const s = await mock(page, { queued: true });
    await page.goto("/live");
    await accountRows(page);
    const row = page.getByTestId("quick-exit-87");
    await row.getByRole("button", { name: /^Exit 50 %/ }).click();
    await expect.poll(() => exits(s).length).toBe(1);
    await expect(row.getByRole("status")).toHaveText("queued…");
    await expect(logLine(page, /ZERODHA-1/)).toContainText("queued: waiting for ZERODHA-1's lane");
    const follows = () => s.gets.filter((g) => g === "/api/execution/exits/q-87").length;
    // review 6 Dec 2026: a minute is not enough (the lane waits up to 120 s): still following, still "queued" at 2 min
    for (let t = 0; t < 120; t += 10) await page.clock.runFor(10_000);
    await expect.poll(follows).toBeGreaterThan(0);
    await expect(row.getByRole("status")).toHaveText("queued…");
    await expect(logLine(page, /ZERODHA-1/)).not.toContainText("check the position before doing anything else");
    const at2min = follows();
    await page.clock.runFor(5_000);
    await expect.poll(follows).toBeGreaterThan(at2min);                          // still asking after 2 min
    for (let t = 0; t < 40; t += 10) await page.clock.runFor(10_000);
    await expect(row.getByRole("status")).toHaveText("CHECK");
    await expect(logLine(page, /ZERODHA-1/)).toContainText("no final answer yet: check the position before doing anything else");
  });

  test("a double click on one share sends one sale; 100 % sends no quantity and a member gets the default reason", async ({ page }) => {
    const s = await mock(page, { ackMs: 300 });
    await page.goto("/live");
    await accountRows(page);
    const row = page.getByTestId("quick-exit-210");
    await expect(row.getByRole("button", { name: /^Exit 50 %/ })).toBeVisible();   // 2 lots: 50 % = 1 lot (25 % is under 1)
    await expect(row.getByRole("button", { name: /^Exit 25 %/ })).toHaveCount(0);
    await row.getByRole("button", { name: /^Exit 100 %/ }).dblclick();
    await expect(row.getByRole("button", { name: /^Exit 100 %/ })).toBeDisabled();   // sending: no second sale
    await expect.poll(() => exits(s).filter((x) => x.url.includes("/210/")).length).toBe(1);
    await page.waitForTimeout(500);
    expect(exits(s).filter((x) => x.url.includes("/210/"))).toHaveLength(1);
    expect(exits(s)[0].body).toMatchObject({ confirm: "EXIT", quantity: null, reason: "exited by the admin" });
  });

  test("the contract's row sells a share in every account on one click, each with its own ack in the log", async ({ page }) => {
    const s = await mock(page);
    await page.goto("/live");
    const bar = page.getByRole("group", { name: "Exit NIFTY 24650 CE in every account now" });
    const clickedAt = await clickClock(page);
    await bar.getByRole("button", { name: /^Exit 50 % of NIFTY 24650 CE in every account now/ }).click();
    await expect.poll(() => exits(s).length).toBe(2);
    const clicked = await clickedAt();
    expect(Math.max(...exits(s).map((x) => x.at)) - clicked).toBeLessThan(250);     // both sent at once
    const q = Object.fromEntries(exits(s).map((x) => [x.url, x.body.quantity]));
    expect(q).toEqual({ "/api/execution/accounts/1/positions/87/exit": 195, "/api/execution/accounts/21/positions/210/exit": 65 });
    expect(exits(s)[0].body.key).not.toEqual(exits(s)[1].body.key);
    await expect(logLine(page, /ZERODHA-1/)).toContainText("195 sold at 140.40");
    await expect(logLine(page, /KOTAK-21/)).toContainText("65 sold at 140.40");
    await page.screenshot({ path: "e2e-out/instant-exit-bar.png" });
  });

  test("the contract's 25 % leaves a 2-lot account open; a refusal says NOT SOLD, an unknown outcome says check first", async ({ page }) => {
    let s = await mock(page);
    await page.goto("/live");
    // 25 % of 6 lots is 1; of 2 lots it is under one lot: KOTAK-21 keeps its position (the button counts 1 lot in all)
    await page.getByRole("button", { name: "Exit 25 % of NIFTY 24650 CE in every account now (1 lot)" }).click();
    await expect.poll(() => exits(s).length).toBe(1);
    expect(exits(s)[0]).toMatchObject({ url: "/api/execution/accounts/1/positions/87/exit", body: { quantity: 65 } });
    await page.waitForTimeout(400);
    expect(exits(s)).toHaveLength(1);
    for (const [status, text, word] of [[409, "NOT SOLD", "NOT SOLD"], [502, "UNKNOWN, check the position before retrying", "CHECK"]] as const) {
      await page.unrouteAll({ behavior: "ignoreErrors" });
      s = await mock(page, { fail21: status });
      await page.goto("/live");
      await page.getByRole("button", { name: /^Exit 50 % of NIFTY 24650 CE in every account now/ }).click();
      await expect(logLine(page, /KOTAK-21/)).toContainText(text);
      await expect(logLine(page, /ZERODHA-1/)).toContainText("sold at 140.40");
      // the row's one word is the worst answer among the accounts
      await expect(page.getByTestId("blotter-group-NIFTY 24650 CE 18 NOV 26").getByRole("status")).toHaveText(word);
    }
  });
});

test("phone Positions: one tap on a % sells it now, no sheet and no arm delay", async ({ page }) => {
  const s = await mock(page);
  await page.goto("/positions");
  const card = page.getByTestId("quick-exit-87");
  await expect(card.getByRole("button", { name: /^Exit 25 %/ })).toBeVisible();
  await expect(card.getByRole("button", { name: /^Exit 75 %/ })).toBeVisible();
  await page.screenshot({ path: `e2e-out/instant-exit-${test.info().project.name}-phone.png`, fullPage: true });
  const tappedAt = await clickClock(page);
  await card.getByRole("button", { name: /^Exit 75 %/ }).tap();
  await expect.poll(() => exits(s).length).toBe(1);
  const tapped = await tappedAt();
  expect(exits(s)[0].at - tapped).toBeLessThan(250);
  expect(exits(s)[0]).toMatchObject({ url: "/api/execution/accounts/1/positions/87/exit", body: { confirm: "EXIT", quantity: 260 } });
  await expect(page.getByRole("dialog")).toHaveCount(0);
  await expect(card.getByRole("status")).toContainText("260 sold at 140.40");
  // the member's account offers an optional reason; empty sends the default
  const member = page.getByTestId("quick-exit-210");
  await expect(member.getByLabel("Reason for this exit (optional)")).toBeVisible();
  await member.getByRole("button", { name: /^Exit 50 %/ }).tap();
  await expect.poll(() => exits(s).length).toBe(2);
  expect(exits(s)[1].body).toMatchObject({ quantity: 65, reason: "exited by the admin" });
});
