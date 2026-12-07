import { expect, type Page, test } from "@playwright/test";

// Delete a workspace (user, 7 Dec 2026: "I should be also able to delete workspace, if by mistake duplicate is created"):
// the platform admin's Family page, one click and a one-click confirm, never a typed word; one that cannot go says why.
// Stored API answers only: nothing reaches the server.
const ME = { user: "satya", admin: true, keycloakAdmin: false, tenants: [{ id: 1, name: "owner", role: "ADMIN", mayAct: true,
  manages: true, control: "ACCOUNT_MODE" }] };
const tenant = (tenantId: number, name: string, accounts: number) => ({ tenantId, tenant: name, accounts, follows: [],
  members: [{ username: "satyatrader", display_name: "Satya", status: "ACTIVE", role: "OWNER", relationship: "SELF",
    last_seen: null, telegram: true, invite: null }] });

async function mock(page: Page) {
  const state = { tenants: [tenant(7, "family-satyatrader", 2), tenant(9, "family-satyatrader2", 0)],
    posts: [] as { url: string; body: unknown }[] };
  const json = (body: unknown) => ({ status: 200, contentType: "application/json", body: JSON.stringify(body) });
  await page.route("**/api/**", async (route) => {
    const req = route.request();
    const p = new URL(req.url()).pathname;
    if (p === "/api/presence") return route.fulfill({ status: 204 });
    if (req.method() === "POST") {
      state.posts.push({ url: p, body: req.postDataJSON() });
      if (p === "/api/execution/workspaces/9/delete") {
        state.tenants = state.tenants.filter((t) => t.tenantId !== 9);
        return route.fulfill(json({ tenantId: 9, deleted: true, how: "DELETED", accounts: 0 }));
      }
      return route.fulfill(json({}));
    }
    if (p === "/api/me") return route.fulfill(json({ mode: "oidc", user: "satya", operator: true, logout: true }));
    if (p === "/api/execution/me") return route.fulfill(json(ME));
    if (p === "/api/execution/admin/members") return route.fulfill(json(state.tenants));
    if (p === "/api/execution/workspaces/7/delete-check") return route.fulfill(json({ tenantId: 7, removable: false,
      how: "CLOSE", reason: "Ravali Kotak Neo 2 cannot be removed now: LIVE today (switch the day to PAPER first)." }));
    if (p === "/api/execution/workspaces/9/delete-check") return route.fulfill(json({ tenantId: 9, removable: true,
      how: "DELETE", reason: null }));
    return route.fulfill(json([]));
  });
  return state;
}

test("a duplicate workspace is deleted with a one-click confirm; one LIVE today says why it cannot go", async ({ page }) => {
  const state = await mock(page);
  await page.goto("/household");
  const live = page.locator('[data-workspace="7"]');
  const dup = page.locator('[data-workspace="9"]');
  await expect(dup).toBeVisible();

  await live.getByRole("button", { name: "Delete" }).click();
  await expect(live.getByRole("alert")).toContainText("LIVE today");
  await expect(live.getByRole("button", { name: /^Yes/ })).toHaveCount(0);
  await live.getByRole("button", { name: "Cancel" }).click();

  await dup.getByRole("button", { name: "Delete" }).click();
  await expect(dup.getByRole("alert")).toContainText("Nothing ever happened there");
  await expect(dup.getByRole("alert").locator("input")).toHaveCount(0);       // no typed confirm
  await dup.getByRole("button", { name: "Yes, delete" }).click();
  await expect(page.getByText("workspace family-satyatrader2 deleted")).toBeVisible();
  await expect(dup).toHaveCount(0);
  await expect(live).toBeVisible();
  expect(state.posts.filter((x) => x.url.endsWith("/delete"))).toEqual([{ url: "/api/execution/workspaces/9/delete", body: {} }]);
});
