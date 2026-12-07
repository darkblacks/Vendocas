# Testes

## Executar
```bash
cd apps/api && mvn verify                         # Java 25 + Docker (Testcontainers)
TEST_DB_URL=jdbc:postgresql://localhost:5432/vendocas_test mvn -Djava.version=21 verify   # Postgres existente, sem Docker
pnpm --filter @vendocas/web test                  # Vitest
E2E_API_LOG=/caminho/api.log E2E_API_URL=http://api:8080 E2E_CONTROL_ADMIN_TOKEN=… pnpm --filter @vendocas/web e2e   # Playwright contra API + web rodando
# E2E_API_URL + E2E_CONTROL_ADMIN_TOKEN: o teste do caixa cria um cupom 100% pelo Control Center para ativar o plano sem provedor de pagamento
```

## Cobertura atual (resultado da última execução: todos passando)
| Suite | O que prova |
|---|---|
| `DomainRulesTest` (12) | meses de calendário ≠ 90 dias, fim de mês, 29/fev, DST (dias × horas, gap), dias úteis, recorrência dia 31, horário de silêncio cruzando meia-noite, CNPJ (inclusive alfanumérico), CPF, EIN, VAT (inclusive EL/GR), segmentos SMS, assinatura Twilio, máquina de estados da assinatura, detecção de laço |
| `SecurityPrimitivesTest` (3) | TOTP RFC 6238, AES-GCM com detecção de adulteração, upload disfarçado rejeitado por magic bytes |
| `TenantIsolationIT` (2) | **Teste H**: token de A com organização B → 403 em 9 módulos; recurso de B com org A → 404; somente-leitura não escreve |
| `WebhookSecurityIT` (3) | assinatura falsa, replay (timestamp antigo), fatura emitida não ativa, duplicidade, PAST_DUE→ACTIVE, reverse charge, checkout pago, verify token Meta |
| `AuthFlowIT` (1) | cadastro sem enumeração, e-mail não verificado, credenciais inválidas, rotação de refresh, detecção de reuso, X-Requested-With |
| `AutomationEngineIT` (4) | **Teste A (lado motor)**: inatividade 3 meses → 1 envio, sem consentimento → SKIPPED, idempotência ao reexecutar; compra durante a espera cancela; automação pausada não envia; descadastrado bloqueado; assinatura suspensa bloqueia |
| `CrashRecoveryIT` (2) | **Teste I**: 2.000 instâncias, 500 com lease expirado de worker morto, 4 workers concorrentes → 2.000 concluídas, 2.000 mensagens, 2.000 chamadas ao provedor, 0 duplicatas; resultado desconhecido → FAILED sem reenvio |
| Vitest (4) | formatação monetária, modelo linear do editor, paridade de chaves pt/es/en |
| `CounterSalesIT` (7) | PDV: reenvio com a mesma `Idempotency-Key` → mesma venda (inclusive 8 envios simultâneos), dados diferentes → 409, compras iguais intencionais continuam possíveis; estorno pelos movimentos do pedido (controle desligado/ligado depois, cancelamento repetido); consentimento explícito por canal e finalidade (Maria/João, revogação, supressão, venda anônima sem contato/consentimento/mensagem); totais por moeda (BRL + USD + cancelada) e valor do estoque por moeda; 1.001 produtos (busca e leitura por código) e 1.001 vendas paginadas; isolamento entre empresas |
| `PosCatalogStockIT` (2) | catálogo, foto, razão de estoque, desconto, cancelamento, relatórios, comprador anônimo |
| `CouponsIT` (3) | cupons só pelo Control Center, cupom mestre 100% sem CNPJ, restrições, esgotamento, desativação |
| Playwright (3) | site em pt com planos da API; cadastro → verificação → login → empresa BR com CNPJ → financeiro → cliente → simulação; **caixa em pt**: leitura de código, resposta de busca atrasada, código inexistente × falha de consulta, venda identificada com autorização explícita, cliente seguinte sem autorização, venda anônima → histórico, estoque e CRM |

Os testes usam um provedor de mensagens **apenas de teste** (`TestProviders`, só no classpath de teste). Nenhum teste
dispara mensagens reais.

## Ainda não coberto por testes automatizados
Importação CSV/XLSX ponta a ponta, campanhas (runner), webhooks SES/Twilio com payloads reais, ligações perdidas via TwiML,
NFS-e, MFA no login, teste de carga (k6/Gatling — pendente), testes de acessibilidade.
