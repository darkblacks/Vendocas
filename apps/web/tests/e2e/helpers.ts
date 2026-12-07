import { expect, type APIRequestContext, type APIResponse } from "@playwright/test";

/** Asserts a successful API answer and returns its JSON body (undefined when empty). */
export async function ok(r: APIResponse): Promise<any> { // eslint-disable-line @typescript-eslint/no-explicit-any
  const text = await r.text();
  expect(r.ok(), `${r.url()} → ${r.status()} ${text}`).toBeTruthy();
  return text ? JSON.parse(text) : undefined;
}

/**
 * Answers the mandatory store set-up wizard through the API (segment, sales model, alert e-mail, WhatsApp and e-mail
 * choices) so the app screens under test are not covered by it. The wizard itself is product UI outside these tests.
 */
export async function completeStoreSetup(request: APIRequestContext, email: string, password: string) {
  const { accessToken } = await ok(await request.post("/api/v1/auth/login", { data: { email, password } }));
  const me = await ok(await request.get("/api/v1/auth/me", { headers: { Authorization: `Bearer ${accessToken}` } }));
  const headers = { Authorization: `Bearer ${accessToken}`, "X-Organization-Id": me.memberships[0].organizationId };
  await ok(await request.put("/api/v1/onboarding", { headers, data: {
    businessSegment: "grocery", salesModel: "B2C", alertEmail: email, whatsappChoice: "CONNECT_OWN", emailChoice: "VENDOCAS_ADDRESS" } }));
  const state = await ok(await request.post("/api/v1/onboarding/complete", { headers }));
  expect(state.completed).toBe(true);
}
