import { expect, test, type APIRequestContext, type Page } from "@playwright/test";
import { completeStoreSetup, ok } from "./helpers";
import { readFileSync } from "node:fs";

/**
 * Counter (PDV) in Portuguese, through the real web app and API: an identified sale (scanned product, explicit message
 * consent), the next customer served without consent, and an anonymous sale — then their effect on the history, the
 * stock and the CRM. Setup (account, store, plan, products) goes through the API; the plan comes from a 100% coupon
 * created with the Control Center token, so no payment provider is involved.
 *
 * Needs: E2E_API_LOG (API log, for the e-mail verification link), E2E_API_URL (API base, for the Control Center
 * endpoint) and E2E_CONTROL_ADMIN_TOKEN. No message provider is configured in this stack: the test asserts that the
 * counter itself sends nothing; real delivery (WhatsApp / SES / Twilio) is validated only in their sandboxes.
 */
const LOG = process.env.E2E_API_LOG ?? "";
const API = process.env.E2E_API_URL ?? "";
const ADMIN = process.env.E2E_CONTROL_ADMIN_TOKEN ?? "";

function latestVerifyToken(): string {
  const all = [...readFileSync(LOG, "utf8").matchAll(/verify-email\?token=([A-Za-z0-9_-]+)/g)];
  return all.at(-1)![1]!;
}

/** The "Cliente novo" block stays open between sales: open it only when its fields are hidden. */
async function openNewCustomer(page: Page) {
  if (!(await page.getByLabel("Nome", { exact: true }).isVisible())) await page.getByText("Cliente novo").click();
}

/** A store on the "Alerta + Vendas" plan (catalogue + counter) with two products; returns what the UI test needs. */
async function storeWithCatalogue(request: APIRequestContext) {
  const stamp = Date.now();
  const email = `balcao-${stamp}@example.com`;
  const password = "Balcao-Forte-2026";
  await ok(await request.post("/api/v1/auth/register", { data: { fullName: "Dona do Balcão", email, password, locale: "pt-BR", timeZone: "America/Sao_Paulo" } }));
  await ok(await request.post("/api/v1/auth/verify-email", { data: { token: latestVerifyToken() } }));
  const { accessToken } = await ok(await request.post("/api/v1/auth/login", { data: { email, password } }));
  const auth = { Authorization: `Bearer ${accessToken}` };
  const org = await ok(await request.post("/api/v1/organizations", { headers: auth, data: {
    legalName: "Mercadinho da Esquina", tradeName: "Mercadinho da Esquina", countryCode: "BR", locale: "pt-BR", timeZone: "America/Sao_Paulo",
    contactEmail: email, taxId: { type: "NONE", value: null, customerType: "INDIVIDUAL" }, acceptTerms: true } }));
  const tenant = { ...auth, "X-Organization-Id": org.id };
  const code = `E2E-${stamp}`;
  await ok(await request.post(`${API}/internal/commercial/coupons`, { headers: { "X-Control-Admin-Token": ADMIN, "X-Control-Actor": "e2e" },
    data: { code, percentOff: 100, planCodes: ["ALERTA_VENDAS"], maxRedemptions: 1 } }));
  const sub = await ok(await request.post("/api/v1/billing/subscription", { headers: tenant, data: { planCode: "ALERTA_VENDAS", method: "CARD", couponCode: code } }));
  expect(sub.status).toBe("ACTIVE");
  await ok(await request.post("/api/v1/products", { headers: tenant, data: {
    name: "Café especial 500 g", priceMinor: 1290, currency: "BRL", barcode: "7891000000017", trackStock: true, initialStock: 10 } }));
  await ok(await request.post("/api/v1/products", { headers: tenant, data: { name: "Pão de queijo", priceMinor: 450, currency: "BRL" } }));
  await completeStoreSetup(request, email, password);
  return { email, password, tenant };
}

test("balcão em português: venda identificada, cliente seguinte sem autorização e venda anônima", async ({ page, request }) => {
  test.skip(!LOG || !API || !ADMIN, "E2E_API_LOG, E2E_API_URL e E2E_CONTROL_ADMIN_TOKEN são necessários");
  const { email, password, tenant } = await storeWithCatalogue(request);

  await page.goto("/pt/login");
  await page.getByLabel("E-mail").fill(email);
  await page.getByLabel("Senha").fill(password);
  await page.getByRole("button", { name: "Entrar" }).click();
  await expect(page).toHaveURL(/\/pt\/app/);
  await page.goto("/pt/app/sales");
  await expect(page.getByText("Nova venda")).toBeVisible();

  const search = page.getByRole("textbox", { name: "Buscar ou ler código de barras" });
  const register = page.getByRole("button", { name: "Registrar venda" });
  const cartLines = page.getByRole("button", { name: "Menos" });

  // 0a) a late answer for an older search never replaces the current results
  await page.route(/\/api\/v1\/products\?.*q=p%C3%A3o/, async (route) => {
    await new Promise((r) => setTimeout(r, 2500));
    await route.fulfill({ json: [{ id: "00000000-0000-0000-0000-000000000001", name: "Resposta atrasada", priceMinor: 1, currency: "BRL",
      unit: "UN", trackStock: false, stockQuantity: 0, lowStock: false, active: true }] });
  });
  await search.fill("pão");
  await page.waitForTimeout(400); // the debounced "pão" search is now in flight (and slow)
  await search.fill("café");
  await expect(page.getByRole("button", { name: /Café especial 500 g/ })).toBeVisible();
  await page.waitForTimeout(2800); // the "pão" answer arrives after the "café" one
  await expect(page.getByText("Resposta atrasada")).toHaveCount(0);
  await expect(page.getByRole("button", { name: /Café especial 500 g/ })).toBeVisible();
  await page.unroute(/\/api\/v1\/products\?.*q=p%C3%A3o/);
  await search.fill("");

  // 0b) a code that does not exist is "not found"; a lookup that fails is reported as a failure, not as "not found"
  await search.fill("0000000000000");
  await search.press("Enter");
  await expect(page.getByText("Nenhum produto com o código 0000000000000.")).toBeVisible();
  await page.route(/\/api\/v1\/products\/lookup/, (route) => route.fulfill({ status: 500, json: { code: "INTERNAL", detail: "boom" } }));
  await search.fill("7891000000017");
  await search.press("Enter");
  await expect(page.getByText(/Não foi possível consultar o código 7891000000017/)).toBeVisible();
  await expect(cartLines).toHaveCount(0);
  await page.unroute(/\/api\/v1\/products\/lookup/);

  // 1) Maria: the scanner reads the barcode + Enter → the coffee enters the cart once; she accepts purchase notices on WhatsApp
  await search.fill("7891000000017");
  await search.press("Enter");
  await expect(cartLines).toHaveCount(1);
  await expect(search).toHaveValue("");
  await openNewCustomer(page);
  await page.getByLabel("Nome", { exact: true }).fill("Maria Balcão");
  await page.getByLabel("Telefone").fill("(11) 98888-1111");
  const whatsapp = page.getByRole("checkbox", { name: "WhatsApp" });
  const notices = page.getByRole("checkbox", { name: "Avisos da compra e lembretes" });
  const offers = page.getByRole("checkbox", { name: "Ofertas e novidades" });
  await expect(whatsapp).not.toBeChecked(); // nothing is pre-ticked
  await whatsapp.check();
  await expect(register).toBeDisabled();    // a channel without a purpose is not a decision
  await notices.check();
  await register.click();
  await expect(page.getByText(/Venda de R\$\s12,90 registrada/)).toBeVisible();

  // 2) João is served next, buys without accepting messages: Maria's choice is not carried over
  await search.fill("café");
  await page.getByRole("button", { name: /Café especial 500 g/ }).click();
  await expect(cartLines).toHaveCount(1);
  await openNewCustomer(page);
  await page.getByLabel("Nome", { exact: true }).fill("João Balcão");
  await page.getByLabel("Telefone").fill("(11) 97777-2222");
  await expect(whatsapp).not.toBeChecked();
  await expect(notices).not.toBeChecked();
  await expect(offers).not.toBeChecked();
  await register.click();
  await expect(page.getByText(/Venda de R\$\s12,90 registrada/)).toBeVisible();

  // 3) anonymous buyer: no customer, no message choices on screen
  await page.getByRole("button", { name: "Vender sem identificar o comprador" }).click();
  await search.fill("pão de");
  await page.getByRole("button", { name: /Pão de queijo/ }).click();
  await expect(whatsapp).toHaveCount(0);
  await register.click();
  await expect(page.getByText(/Venda de R\$\s4,50 registrada/)).toBeVisible();

  // history: the three sales, the anonymous one without a customer; the identified sale opens with its item
  await page.getByRole("tab", { name: "Vendas" }).click();
  const rows = page.locator("tbody tr");
  await expect(rows.filter({ hasText: "Maria Balcão" })).toHaveCount(1);
  await expect(rows.filter({ hasText: "João Balcão" })).toHaveCount(1);
  await expect(rows.filter({ hasText: "Sem cadastro" })).toHaveCount(1);
  await expect(page.getByText(/3 vendas?/)).toBeVisible();
  await rows.filter({ hasText: "Maria Balcão" }).getByRole("button").click();
  await expect(page.getByRole("dialog").getByText("1 × Café especial 500 g")).toBeVisible();
  await page.keyboard.press("Escape");

  // stock: two coffees left the shelf (10 → 8)
  const coffee = await ok(await request.get("/api/v1/products/lookup?code=7891000000017", { headers: tenant }));
  expect(coffee.stockQuantity).toBe(8);

  // CRM: Maria and João are customers with a purchase; only Maria has consent, and only for what she accepted
  const contacts = await ok(await request.get("/api/v1/contacts?size=10", { headers: tenant }));
  const byName = Object.fromEntries(contacts.items.map((c: { name: string; id: string }) => [c.name, c.id]));
  expect(Object.keys(byName).sort()).toEqual(["João Balcão", "Maria Balcão"]); // the anonymous sale created no contact
  const mariaConsents = await ok(await request.get(`/api/v1/contacts/${byName["Maria Balcão"]}/consents`, { headers: tenant }));
  expect(mariaConsents.map((c: { channel: string; purpose: string; status: string }) => `${c.channel}:${c.purpose}:${c.status}`).sort())
    .toEqual(["WHATSAPP:SERVICE_REMINDER:GRANTED", "WHATSAPP:TRANSACTIONAL:GRANTED"]);
  expect(await ok(await request.get(`/api/v1/contacts/${byName["João Balcão"]}/consents`, { headers: tenant }))).toEqual([]);
  for (const id of Object.values(byName)) {
    const timeline = await ok(await request.get(`/api/v1/contacts/${id}/timeline`, { headers: tenant }));
    expect(timeline.filter((e: { kind: string; type: string }) => e.kind === "EVENT" && e.type === "PURCHASE_COMPLETED")).toHaveLength(1);
    expect(timeline.filter((e: { kind: string }) => e.kind === "MESSAGE")).toHaveLength(0); // the counter sends nothing by itself
  }
  const summary = await ok(await request.get("/api/v1/sales/summary", { headers: tenant }));
  expect(summary).toMatchObject({ sales: 3, currency: "BRL", totalMinor: 1290 + 1290 + 450, multiCurrency: false });
});
