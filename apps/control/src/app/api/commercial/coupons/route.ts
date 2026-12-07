import { z } from "zod";
import { requireAuth } from "@/server/auth";
import { body, handle, json } from "@/server/http";
import { couponRedemptions, coupons, createCoupon, updateCoupon } from "@/server/commercial";

export const dynamic = "force-dynamic";
const Target = z.enum(["TEST", "LIVE"]);
const Plan = z.enum(["ALERTA", "ALERTA_VENDAS", "ILIMITADO"]);
const StripeCoupon = z.string().regex(/^[A-Za-z0-9_-]{3,100}$/);

const Create = z.object({
  target: Target, code: z.string().trim().toUpperCase().regex(/^[A-Z0-9][A-Z0-9_-]{2,39}$/),
  description: z.string().max(200).nullable().optional(), percentOff: z.number().int().min(1).max(100),
  planCodes: z.array(Plan).max(3).nullable().optional(), maxRedemptions: z.number().int().positive().max(1_000_000).nullable().optional(),
  expiresAt: z.string().datetime().nullable().optional(), stripeCouponId: StripeCoupon.nullable().optional(),
});
const Update = z.object({
  target: Target, id: z.string().uuid(), active: z.boolean().optional(), description: z.string().max(200).nullable().optional(),
  maxRedemptions: z.number().int().positive().max(1_000_000).nullable().optional(), expiresAt: z.string().datetime().nullable().optional(),
  clearExpiry: z.boolean().optional(), stripeCouponId: StripeCoupon.nullable().optional(),
});

/** Coupons of the selected environment; with ?id=… the stores that used that coupon. */
export const GET = handle(async (req: Request) => {
  const ctx = await requireAuth(req, { role: "VIEWER" });
  const url = new URL(req.url);
  const target = Target.parse(url.searchParams.get("target") ?? "TEST");
  const id = url.searchParams.get("id");
  if (id) return json({ target, redemptions: await couponRedemptions(ctx, target, z.string().uuid().parse(id)) });
  return json({ target, coupons: await coupons(ctx, target) });
});

/** OWNER with recent re-authentication: a coupon can give plans away. */
export const POST = handle(async (req: Request) => {
  const ctx = await requireAuth(req, { role: "OWNER", reauth: true });
  const { target, ...c } = await body(req, (v) => Create.parse(v));
  return json(await createCoupon(ctx, target, c));
});

export const PUT = handle(async (req: Request) => {
  const ctx = await requireAuth(req, { role: "OWNER", reauth: true });
  const { target, id, ...change } = await body(req, (v) => Update.parse(v));
  return json(await updateCoupon(ctx, target, id, change));
});
