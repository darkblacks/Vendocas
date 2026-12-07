"use client";
import { useState } from "react";
import { call, message } from "@/lib/client";
import { usePoll } from "@/lib/use-poll";
import { useMe } from "@/lib/use-me";
import { Alert, Badge, Button, Card, Field, Input, Table, Td, Title, cn, fmt } from "@/components/ui";
import { PLAN_LABEL, STATUS_LABEL, type Coupon, type CouponRedemption, type Target } from "@/lib/commercial";

const PLANS = ["ALERTA", "ALERTA_VENDAS", "ILIMITADO"] as const;
const ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"; // no 0/O/1/I: codes are read and typed by people

/** Random, hard-to-guess code (crypto RNG). */
function randomCode(prefix: string, length = 12): string {
  const bytes = crypto.getRandomValues(new Uint8Array(length));
  return `${prefix}-${Array.from(bytes, (b) => ALPHABET[b % ALPHABET.length]).join("")}`;
}

/** Cupons: descontos para os lojistas (100% = plano cortesia, sem cartão). Só o dono cria e altera. */
export default function CouponsPage() {
  const me = useMe();
  const [target, setTarget] = useState<Target>("TEST");
  const q = usePoll<{ coupons: Coupon[] }>(`/api/commercial/coupons?target=${target}`, 0);
  const canEdit = me?.role === "OWNER";
  const [open, setOpen] = useState<string | null>(null);
  return (
    <div className="space-y-4">
      <div>
        <h1 className="text-2xl font-semibold">Cupons</h1>
        <p className="text-sm text-muted-foreground">
          O lojista digita o código ao assinar. <strong>100%</strong> libera o plano na hora, sem cartão e sem cobrança (plano cortesia).
          Descontos parciais são aplicados no checkout da Stripe e precisam do ID do cupom criado lá.
        </p>
      </div>
      <div role="radiogroup" aria-label="Ambiente" className="inline-flex gap-1 rounded-lg bg-muted p-1">
        {([["TEST", "Homologação"], ["LIVE", "Produção"]] as const).map(([v, l]) => (
          <button key={v} type="button" role="radio" aria-checked={target === v} onClick={() => setTarget(v)}
            className={cn("min-h-9 rounded-md px-3 text-sm", target === v ? "bg-card font-medium shadow-sm" : "text-muted-foreground")}>{l}</button>
        ))}
      </div>
      {q.error && <Alert tone="bad">{q.error}</Alert>}
      {!canEdit && q.data && <Alert tone="info">Somente o dono pode criar ou alterar cupons.</Alert>}
      {canEdit && <CreateCard key={target} target={target} onSaved={q.reload} />}
      <Card>
        <Title>Cupons cadastrados</Title>
        {!q.data && !q.error && <p className="text-sm text-muted-foreground">Carregando…</p>}
        {q.data && q.data.coupons.length === 0 && <p className="text-sm text-muted-foreground">Nenhum cupom ainda.</p>}
        {q.data && q.data.coupons.length > 0 && (
          <Table head={["Código", "Desconto", "Planos", "Usos", "Validade", "Status", ""]}>
            {q.data.coupons.map((c) => (
              <CouponRow key={c.id} c={c} target={target} canEdit={canEdit} onSaved={q.reload} open={open === c.id} onToggle={() => setOpen(open === c.id ? null : c.id)} />
            ))}
          </Table>
        )}
      </Card>
    </div>
  );
}

function CreateCard({ target, onSaved }: { target: Target; onSaved: () => void }) {
  const empty = { code: "", percent: "10", plans: [] as string[], max: "", expires: "", stripe: "", description: "" };
  const [f, setF] = useState(empty);
  const [busy, setBusy] = useState(false);
  const [msg, setMsg] = useState<{ tone: "ok" | "bad"; text: string } | null>(null);
  const percent = Number(f.percent);
  const master = () => setF({ ...empty, code: randomCode("MESTRE"), percent: "100", description: "Cupom mestre: 100% em todos os planos" });

  const save = async () => {
    setBusy(true); setMsg(null);
    try {
      await call("/api/commercial/coupons", { method: "POST", body: {
        target, code: f.code.trim().toUpperCase(), percentOff: percent, description: f.description.trim() || null,
        planCodes: f.plans.length ? f.plans : null, maxRedemptions: f.max ? Number(f.max) : null,
        expiresAt: f.expires ? new Date(`${f.expires}T23:59:59`).toISOString() : null, stripeCouponId: percent < 100 && f.stripe.trim() ? f.stripe.trim() : null,
      } });
      setMsg({ tone: "ok", text: `Cupom ${f.code.trim().toUpperCase()} criado` });
      setF(empty);
      onSaved();
    } catch (e) { setMsg({ tone: "bad", text: message(e) }); } finally { setBusy(false); }
  };

  return (
    <Card>
      <Title actions={<Button variant="outline" onClick={master}>Gerar cupom mestre (100%)</Button>}>Novo cupom</Title>
      <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
        <Field id="code" label="Código" hint="3 a 40 letras, números, - ou _. Prefira códigos longos para 100%.">
          <div className="flex gap-2">
            <Input id="code" value={f.code} maxLength={40} autoComplete="off" onChange={(e) => setF({ ...f, code: e.target.value.toUpperCase().replace(/\s/g, "") })} />
            <Button variant="outline" onClick={() => setF({ ...f, code: randomCode(percent >= 100 ? "FREE" : "PROMO", 8) })}>Gerar</Button>
          </div>
        </Field>
        <Field id="percent" label="Desconto (%)" hint={percent >= 100 ? "Plano cortesia: sem cartão, sem cobrança." : "Aplicado no checkout da Stripe."}>
          <Input id="percent" type="number" min={1} max={100} value={f.percent} onChange={(e) => setF({ ...f, percent: e.target.value })} />
        </Field>
        <Field id="desc" label="Descrição (interna)"><Input id="desc" maxLength={200} value={f.description} onChange={(e) => setF({ ...f, description: e.target.value })} /></Field>
        <fieldset className="space-y-1">
          <legend className="text-sm font-medium">Planos</legend>
          <div className="flex flex-wrap gap-3 text-sm">
            {PLANS.map((p) => (
              <label key={p} className="flex items-center gap-1.5">
                <input type="checkbox" checked={f.plans.includes(p)} onChange={(e) => setF({ ...f, plans: e.target.checked ? [...f.plans, p] : f.plans.filter((x) => x !== p) })} />
                {PLAN_LABEL[p]}
              </label>
            ))}
          </div>
          <p className="text-xs text-muted-foreground">Nenhum marcado = todos os planos.</p>
        </fieldset>
        <Field id="max" label="Limite de usos" hint="Vazio = ilimitado."><Input id="max" type="number" min={1} value={f.max} onChange={(e) => setF({ ...f, max: e.target.value })} /></Field>
        <Field id="exp" label="Válido até" hint="Vazio = sem validade."><Input id="exp" type="date" value={f.expires} onChange={(e) => setF({ ...f, expires: e.target.value })} /></Field>
        {percent < 100 && (
          <Field id="stripe" label="ID do cupom na Stripe" hint="Obrigatório para o desconto funcionar no checkout (Stripe → Produtos → Cupons).">
            <Input id="stripe" value={f.stripe} placeholder="ex.: 50OFF" onChange={(e) => setF({ ...f, stripe: e.target.value })} />
          </Field>
        )}
      </div>
      {msg && <div className="mt-3"><Alert tone={msg.tone}>{msg.text}</Alert></div>}
      <div className="mt-3"><Button loading={busy} disabled={!f.code || !(percent >= 1 && percent <= 100)} onClick={save}>Criar cupom</Button></div>
    </Card>
  );
}

function CouponRow({ c, target, canEdit, onSaved, open, onToggle }:
  { c: Coupon; target: Target; canEdit: boolean; onSaved: () => void; open: boolean; onToggle: () => void }) {
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [copied, setCopied] = useState(false);
  const expired = !!c.expiresAt && new Date(c.expiresAt) < new Date();
  const exhausted = c.maxRedemptions != null && c.timesRedeemed >= c.maxRedemptions;
  const toggle = async () => {
    setBusy(true); setErr(null);
    try { await call("/api/commercial/coupons", { method: "PUT", body: { target, id: c.id, active: !c.active } }); onSaved(); }
    catch (e) { setErr(message(e)); } finally { setBusy(false); }
  };
  const copy = async () => { try { await navigator.clipboard.writeText(c.code); setCopied(true); setTimeout(() => setCopied(false), 1500); } catch { /* clipboard blocked */ } };
  return (
    <>
      <tr className="border-t border-border">
        <Td><button type="button" onClick={copy} className="font-mono text-sm" title="Copiar código">{c.code}</button>{copied && <span className="ml-2 text-xs text-success">copiado</span>}
          {c.description && <span className="block text-xs text-muted-foreground">{c.description}</span>}</Td>
        <Td>{c.percentOff === 100 ? <Badge tone="info">100% · cortesia</Badge> : `${c.percentOff}%`}
          {c.percentOff < 100 && !c.stripeCouponId && <span className="block text-xs text-danger">sem cupom Stripe</span>}</Td>
        <Td className="text-xs">{c.planCodes.length ? c.planCodes.map((p) => PLAN_LABEL[p] ?? p).join(", ") : "Todos"}</Td>
        <Td>{c.timesRedeemed}{c.maxRedemptions != null ? ` / ${c.maxRedemptions}` : ""}</Td>
        <Td className="text-xs">{c.expiresAt ? fmt(c.expiresAt) : "—"}</Td>
        <Td><Badge tone={!c.active ? "neutral" : expired || exhausted ? "warn" : "ok"}>{!c.active ? "Desativado" : expired ? "Expirado" : exhausted ? "Esgotado" : "Ativo"}</Badge></Td>
        <Td className="space-x-2 whitespace-nowrap">
          <Button variant="outline" onClick={onToggle}>{open ? "Fechar" : "Usos"}</Button>
          {canEdit && <Button variant="outline" loading={busy} onClick={toggle}>{c.active ? "Desativar" : "Reativar"}</Button>}
          {err && <span className="block text-xs text-danger">{err}</span>}
        </Td>
      </tr>
      {open && <tr><td colSpan={7} className="bg-muted/40 px-3 py-2"><Redemptions id={c.id} target={target} /></td></tr>}
    </>
  );
}

function Redemptions({ id, target }: { id: string; target: Target }) {
  const q = usePoll<{ redemptions: CouponRedemption[] }>(`/api/commercial/coupons?target=${target}&id=${id}`, 0);
  if (q.error) return <Alert tone="bad">{q.error}</Alert>;
  if (!q.data) return <p className="text-sm text-muted-foreground">Carregando…</p>;
  if (!q.data.redemptions.length) return <p className="text-sm text-muted-foreground">Ainda não foi usado.</p>;
  return (
    <ul className="space-y-1 text-sm">
      {q.data.redemptions.map((r) => (
        <li key={`${r.organization_id}-${r.created_at}`}>{fmt(r.created_at)} · <strong>{r.trade_name}</strong> · {PLAN_LABEL[r.plan_code] ?? r.plan_code} · {STATUS_LABEL[r.subscription_status] ?? r.subscription_status}</li>
      ))}
    </ul>
  );
}
