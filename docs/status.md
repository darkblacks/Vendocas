# Relatório de status (2026-12-07)

Legenda: **Implementado** = código presente e compilando · **Testado** = coberto por testes automatizados que passam
(Postgres real; provedores externos substituídos por um provedor de teste) · **Sandbox** = validado contra o ambiente de
testes do provedor · **Produção** = validado em produção · **Depende** = credenciais/aprovações externas.

| Área | Implementado | Testado | Sandbox | Produção | Depende de |
|---|---|---|---|---|---|
| Cadastro, verificação de e-mail, login, refresh rotativo, reset de senha | ✓ | ✓ (IT + E2E) | — | ✕ | SES para e-mails reais |
| MFA (TOTP) | ✓ | parcial (TOTP RFC) | — | ✕ | — |
| Multiempresa, RBAC, isolamento | ✓ | ✓ (Teste H) | — | ✕ | — |
| Empresa + identificação fiscal (CNPJ/CPF/EIN/VAT) + VIES | ✓ | ✓ formato; VIES ✕ | ✕ | ✕ | acesso ao VIES |
| Planos e preços (USD) | ✓ | ✓ (E2E) | — | ✕ | preços BRL/EUR + Stripe Price IDs |
| Assinatura por cartão (Checkout) | ✓ | webhooks ✓ | ✕ | ✕ | conta Stripe |
| Fatura empresarial (send_invoice) | ✓ | webhooks ✓ | ✕ | ✕ | conta Stripe + meios habilitados |
| Inadimplência, upgrade/downgrade, cancelamento | ✓ | estados ✓ | ✕ | ✕ | Stripe |
| Créditos (reserva/débito/liberação, limites) | ✓ | ✓ (via motor) | — | ✕ | tarifas de uso |
| Stripe Tax / reverse charge | ✓ (delegado) | parcial | ✕ | ✕ | registros fiscais no Stripe |
| NFS-e (Focus NFe) | ✓ | ✕ | ✕ | ✕ | token + homologação municipal |
| Contatos, tags, campos, timeline | ✓ | ✓ (E2E criação) | — | ✕ | — |
| Vendocas Vendas (PDV): venda por valor/catálogo, comprador anônimo, estoque, cancelamento, histórico | ✓ | ✓ (`CounterSalesIT`, `PosCatalogStockIT`, E2E caixa em pt) | — | ✕ | — |
| Importação CSV/XLSX com mapeamento, prévia, reversão | ✓ | ✕ | — | ✕ | — |
| Consentimento, evidência, supressão, política por país | ✓ | ✓ | — | ✕ | revisão jurídica |
| Motor de automações (gatilhos, esperas, condições, ações) | ✓ | ✓ | — | ✕ | — |
| Crash recovery sem perda/duplicidade | ✓ | ✓ (Teste I) | — | ✕ | — |
| Editor simples + visual (React Flow), simulação, estimativa, teste | ✓ | simulação ✓ (E2E) | — | ✕ | — |
| E-mail (SES): domínio DKIM, remetente gerenciado, envio, eventos SNS | ✓ | envio via provedor de teste | ✕ | ✕ | AWS SES |
| WhatsApp (Embedded Signup, templates, envio, webhooks) | ✓ | assinatura ✓ | ✕ | ✕ | app Meta / Tech Provider |
| SMS/MMS Twilio (números, envio, STOP, A2P) | ✓ | assinatura ✓ | ✕ | ✕ | conta Twilio, registros |
| Ligações perdidas (Twilio Voice, PBX API) | ✓ | ✕ | ✕ | ✕ | número Twilio |
| Campanhas diárias com foto | ✓ | ✕ | — | ✕ | storage S3/R2 + canal |
| Conversas (caixa de entrada, janela 24 h) | ✓ | ✕ | — | ✕ | canal |
| SDK de rastreamento + abandono | ✓ | ✕ | — | ✕ | — |
| Dashboard, relatórios, atribuição | ✓ | ✕ | — | ✕ | — |
| Privacidade (exportação, exclusão, solicitações) | ✓ | ✕ | — | ✕ | — |
| Painel administrativo da plataforma | ✓ | ✕ | — | ✕ | — |
| Docker, Compose, Caddy, CI/CD, backup/restore, alertas | ✓ | CI não executado ainda | — | ✕ | servidor, registry, bucket |

## Testes de aceite (seção 32 do escopo)
| Teste | Situação |
|---|---|
| A — empresa BR, US$ 10, e-mail, inatividade | Fluxo de UI e motor testados; pagamento e envio reais dependem de Stripe + SES |
| B — empresa EUA com SMS | Implementado; depende de Twilio + A2P aprovado |
| C — empresa UE com VAT | Implementado (VIES, reverse charge via Stripe Tax); depende de Stripe Tax |
| D — WhatsApp real | Implementado; depende de app Meta aprovado |
| E — telefonia | Implementado; depende de número Twilio |
| F — campanha diária | Implementado; depende de storage + canal + créditos |
| G — pagamento por fatura | Implementado e testado via webhooks; depende de Stripe |
| H — segurança entre empresas | **Testado (passa)** |
| I — recuperação de falha | **Testado (passa)** com 2.000 instâncias |

## Fluxo de balcão (PDV) — evidências de 2026-12-07
Revisão de referência: `main` em `db5c6ea`. Os 7 cenários de `CounterSalesIT` foram executados **contra esse commit e
falham** (6 falhas + 1 erro); com a correção, todos passam.

| Problema | Reproduzido em `db5c6ea` | Correção | Prova |
|---|---|---|---|
| Venda duplicada ao reenviar após perder a resposta | cada envio gerava um `externalId` novo; reenvios simultâneos → 409 | `Idempotency-Key` por tentativa (gerada no caixa, reaproveitada no reenvio); `sale_requests` com PK (empresa, chave) reivindicada antes de qualquer efeito; mesma chave + dados diferentes → 409 `IDEMPOTENCY_KEY_REUSED` | `aSaleResentAfterALostResponseIsRegisteredOnce`, `concurrentResendsOfTheSameAttemptCreateOneSale` (8 envios simultâneos → 1 venda, 1 baixa, 1 `PURCHASE_COMPLETED`), `idempotencyKeysBelongToOneStore` |
| Estorno seguia a configuração atual de estoque | vender 3 com controle, desligar, cancelar → saldo 7 (esperado 10) | o cancelamento devolve o saldo líquido dos movimentos `SALE`/`SALE_CANCELED` ligados ao pedido; trilha mantida no razão | `cancellingReturnsExactlyTheUnitsTheSaleTookOut` (3 devolvidas; inverso sem invenção de saldo; repetir → 409 sem alterar saldo; outra empresa → 404) |
| Autorização de mensagens no balcão | WhatsApp pré-marcado e reaproveitado; API concedia as 4 finalidades (Maria recebia MARKETING/REACTIVATION) | nada pré-marcado; canais **e** finalidades explícitos (`alertPurposes`, obrigatório com `alertConsents`); troca de comprador limpa a escolha; não sobrescreve WITHDRAWN/DENIED nem supressão; resposta informa o que não foi gravado | `messageConsentFollowsTheExplicitChoiceForThatCustomer` + E2E (João depois de Maria → nenhuma autorização) |
| Indicadores somando moedas | `sum(amount_minor)` + `max(currency)` | resumo de vendas, ticket, canal/pagamento e valor do estoque por moeda (`byCurrency`, `multiCurrency`); leitura simples mantida com uma moeda; canceladas contadas à parte | `summariesKeepEachCurrencyApart` (BRL 100 + USD 100 + 1 cancelada) |
| Catálogo e histórico limitados a 1.000 | busca local sobre os primeiros 1.000; histórico truncado | busca no servidor (nome/SKU/código, paginada, `%`/`_` literais), `GET /products/lookup?code=` para o leitor (404 ≠ falha), histórico com paginação por cursor (`occurredAt`,`id`) estável mesmo com empates | `theCounterReachesTheWholeCatalogueAndTheHistoryEveryPage` (1.001 produtos; 1.001 vendas com horários repetidos, sem repetição entre páginas, a mais antiga abre) + E2E (resposta atrasada não substitui a atual; código inexistente ≠ falha de consulta) |

Execução (servidor de homologação, 2026-12-07): `mvn verify` — 20 unitários + 74 de integração, todos passando (Java 25, Postgres 17 via
Testcontainers; `MarketsPlansCrmIT` passou a declarar as finalidades do consentimento); Vitest (4 arquivos) e `tsc` do web e do cliente tipado; Playwright 1.65.1 contra API + `next start` reais
(3/3): **venda identificada lida pelo código de barras, cliente seguinte sem autorização e venda anônima**, com efeito no
histórico, no estoque e no CRM. Contrato `packages/contracts/openapi.json` e `@vendocas/api-client` regenerados da API.

Comunicação: nenhum provedor real participa. No backend, `TestProviders` confirma que o caixa não envia nada; no E2E não há
provedor configurado e a linha do tempo não ganha mensagens. **Depende de sandbox/homologação externa**: entrega real por
WhatsApp (Meta), e-mail (SES) e SMS (Twilio) disparada por automações após a venda, e o comportamento do leitor de código de
barras físico (o E2E simula a digitação + Enter).

## Limitações conhecidas
* JDK 25 não estava disponível no ambiente de desenvolvimento; o código foi compilado/testado com JDK 21 (`-Djava.version=21`)
  e não usa APIs exclusivas do 25. CI e Docker usam Java 25 — **a primeira execução do CI confirmará**.
* Não há fila de e-mails de resposta, expurgo por retenção, teste de carga nem RLS no banco (ver roadmap).
* O app legado (ERP financeiro local em Node/SQLite) foi preservado em `legacy/erp-financeiro-local/` sem alterações.
