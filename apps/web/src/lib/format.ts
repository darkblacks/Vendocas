const ZERO_DECIMAL = new Set(["JPY", "KRW"]);

export function money(minor: number | null | undefined, currency: string | null | undefined, locale?: string): string {
  if (minor == null || !currency) return "—";
  const factor = ZERO_DECIMAL.has(currency) ? 1 : 100;
  return new Intl.NumberFormat(locale, { style: "currency", currency }).format(minor / factor);
}

export function dateTime(iso: string | null | undefined, locale?: string, timeZone?: string): string {
  if (!iso) return "—";
  return new Intl.DateTimeFormat(locale, { dateStyle: "medium", timeStyle: "short", timeZone }).format(new Date(iso));
}

export function date(iso: string | null | undefined, locale?: string): string {
  if (!iso) return "—";
  return new Intl.DateTimeFormat(locale, { dateStyle: "medium" }).format(new Date(iso));
}

export function toMinor(value: string): number {
  const n = Number(value.replace(",", "."));
  return Number.isFinite(n) ? Math.round(n * 100) : 0;
}

/** Last-resort label for an internal code without a translation: "PURCHASE_COMPLETED" → "Purchase completed". */
export function humanize(code: string | null | undefined): string {
  if (!code) return "";
  const s = code.replaceAll("_", " ").toLowerCase();
  return s.charAt(0).toUpperCase() + s.slice(1);
}

/** "R$ 100,00 · US$ 100,00": amounts of several currencies side by side, never added together. */
export function moneyByCurrency(rows: { currency: string; minor: number | null | undefined }[], locale?: string): string {
  return rows.length ? rows.map((r) => money(r.minor ?? 0, r.currency, locale)).join(" · ") : "—";
}
