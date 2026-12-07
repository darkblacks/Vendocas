package com.platform.it;

import com.jayway.jsonpath.JsonPath;
import com.platform.consent.ConsentService;
import com.platform.shared.Ids;
import com.platform.support.Fixtures;
import com.platform.support.IntegrationTest;
import com.platform.support.TestProviders;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The counter (PDV) flow end to end on the API: a sale resent after a lost response is registered once (also under
 * concurrency), cancelling reverses exactly what the sale moved in stock, message consent follows the operator's
 * explicit choice, money summaries never mix currencies, and the catalogue / history are reachable beyond 1,000 rows.
 */
class CounterSalesIT extends IntegrationTest {
    @Autowired MockMvc mvc;
    @Autowired Fixtures fx;
    @Autowired JdbcTemplate jdbc;
    @Autowired ConsentService consents;

    /** A store on the paid plan (catalogue + sales registry). */
    record Store(Fixtures.Tenant t) {
        String org() { return t.orgId().toString(); }
    }

    Store store() {
        var t = fx.brazil();
        fx.activeSubscription(t.orgId(), "ALERTA_VENDAS");
        return new Store(t);
    }

    ResultActions call(Store s, MockHttpServletRequestBuilder b, String json) throws Exception { return call(s, b, json, null); }

    ResultActions call(Store s, MockHttpServletRequestBuilder b, String json, String key) throws Exception {
        b.header("Authorization", "Bearer " + s.t().token()).header("X-Organization-Id", s.org());
        if (key != null) b.header("Idempotency-Key", key);
        if (json != null) b.contentType(MediaType.APPLICATION_JSON).content(json);
        return mvc.perform(b);
    }

    static String body(ResultActions r) throws Exception { return r.andReturn().getResponse().getContentAsString(); }

    String product(Store s, String name, long price, String currency, boolean track, int initialStock, String barcode) throws Exception {
        String json = """
                {"name":"%s","priceMinor":%d,"currency":"%s","trackStock":%s,"initialStock":%d%s}"""
                .formatted(name, price, currency, track, initialStock, barcode == null ? "" : ",\"barcode\":\"" + barcode + "\"");
        return JsonPath.read(body(call(s, post("/api/v1/products"), json).andExpect(status().isOk())), "$.id");
    }

    int stock(String productId) {
        return jdbc.queryForObject("SELECT stock_quantity FROM products WHERE id = ?::uuid", Integer.class, productId);
    }

    long count(String sql, Object... args) { return jdbc.queryForObject(sql, Long.class, args); }

    // ------------------------------------------------------------------ 1. idempotency

    @Test
    void aSaleResentAfterALostResponseIsRegisteredOnce() throws Exception {
        var s = store();
        String beer = product(s, "Cerveja", 1000, "BRL", true, 10, null);
        String sale = """
                {"customer":{"name":"Maria","phone":"(11) 91234-1111"},"items":[{"productId":"%s","quantity":2}],"paymentMethod":"PIX","salesChannel":"STORE"}"""
                .formatted(beer);
        String key = "pos-" + UUID.randomUUID();

        // the API writes the sale; the cash register never sees the answer and resends the same attempt
        String first = body(call(s, post("/api/v1/sales"), sale, key).andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(false)));
        String retry = body(call(s, post("/api/v1/sales"), sale, key).andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(true)));
        String orderId = JsonPath.read(first, "$.orderId");
        assertThat((String) JsonPath.read(retry, "$.orderId")).isEqualTo(orderId);
        assertThat((Integer) JsonPath.read(retry, "$.totalMinor")).isEqualTo(2000);

        String contact = JsonPath.read(first, "$.contactId");
        assertThat(count("SELECT count(*) FROM orders WHERE organization_id = ?::uuid AND sales_channel IS NOT NULL", s.org())).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM order_items WHERE order_id = ?::uuid", orderId)).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM stock_movements WHERE order_id = ?::uuid AND kind = 'SALE'", orderId)).isEqualTo(1);
        assertThat(stock(beer)).isEqualTo(8);
        assertThat(count("SELECT count(*) FROM contact_events WHERE contact_id = ?::uuid AND type = 'PURCHASE_COMPLETED'", contact)).isEqualTo(1);
        assertThat(count("SELECT lifetime_value_minor FROM contacts WHERE id = ?::uuid", contact)).isEqualTo(2000);

        // the same attempt with different data is refused, never a second sale
        call(s, post("/api/v1/sales"), sale.replace("\"quantity\":2", "\"quantity\":3"), key).andExpect(status().isConflict())
                .andExpect(jsonPath("$.reason").value("IDEMPOTENCY_KEY_REUSED"));
        assertThat(stock(beer)).isEqualTo(8);

        // two purchases that are intentionally identical (two attempts) are two sales
        call(s, post("/api/v1/sales"), sale, "pos-" + UUID.randomUUID()).andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(false));
        call(s, post("/api/v1/sales"), sale, "pos-" + UUID.randomUUID()).andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(false));
        // and clients that do not send a key keep working as before
        call(s, post("/api/v1/sales"), sale).andExpect(status().isOk());
        assertThat(count("SELECT count(*) FROM orders WHERE organization_id = ?::uuid AND sales_channel IS NOT NULL", s.org())).isEqualTo(4);
        assertThat(stock(beer)).isEqualTo(2);
        call(s, post("/api/v1/sales"), sale, "bad key!").andExpect(status().isBadRequest());
    }

    @Test
    void concurrentResendsOfTheSameAttemptCreateOneSale() throws Exception {
        var s = store();
        String beer = product(s, "Cerveja", 1000, "BRL", true, 50, null);
        String sale = """
                {"customer":{"name":"Bruno","phone":"(11) 91234-2222"},"items":[{"productId":"%s","quantity":1}],"paymentMethod":"CASH","salesChannel":"STORE"}"""
                .formatted(beer);
        String key = "pos-" + UUID.randomUUID();
        int n = 8;
        var pool = Executors.newFixedThreadPool(n);
        var start = new CountDownLatch(1);
        List<Future<String>> results = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            results.add(pool.submit(() -> {
                start.await();
                return body(call(s, post("/api/v1/sales"), sale, key).andExpect(status().isOk()));
            }));
        }
        start.countDown();
        Set<String> orders = new HashSet<>();
        int fresh = 0;
        for (var f : results) {
            String r = f.get(60, TimeUnit.SECONDS);
            orders.add(JsonPath.read(r, "$.orderId"));
            if (!(Boolean) JsonPath.read(r, "$.replayed")) fresh++;
        }
        pool.shutdown();
        assertThat(orders).hasSize(1);
        assertThat(fresh).isEqualTo(1);
        assertThat(count("SELECT count(*) FROM orders WHERE organization_id = ?::uuid AND sales_channel IS NOT NULL", s.org())).isEqualTo(1);
        assertThat(stock(beer)).isEqualTo(49);
        assertThat(count("SELECT count(*) FROM contact_events e JOIN contacts c ON c.id = e.contact_id WHERE c.organization_id = ?::uuid AND e.type = 'PURCHASE_COMPLETED'",
                s.org())).isEqualTo(1);
    }

    // ------------------------------------------------------------------ 2. cancellation reverses what the sale moved

    void setTracking(Store s, String productId, String name, boolean track) throws Exception {
        call(s, put("/api/v1/products/" + productId), """
                {"name":"%s","priceMinor":1000,"currency":"BRL","trackStock":%s}""".formatted(name, track)).andExpect(status().isOk());
    }

    @Test
    void cancellingReturnsExactlyTheUnitsTheSaleTookOut() throws Exception {
        var s = store();
        // sold with stock control on, control turned off before cancelling: the 3 units come back
        String a = product(s, "Produto A", 1000, "BRL", true, 10, null);
        String saleA = JsonPath.read(body(call(s, post("/api/v1/sales"), """
                {"items":[{"productId":"%s","quantity":3}],"paymentMethod":"CASH","salesChannel":"STORE"}""".formatted(a), "pos-" + UUID.randomUUID())
                .andExpect(status().isOk())), "$.orderId");
        assertThat(stock(a)).isEqualTo(7);
        setTracking(s, a, "Produto A", false);
        call(s, post("/api/v1/sales/" + saleA + "/cancel"), "{\"reason\":\"Devolução\"}").andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELED"));
        assertThat(stock(a)).isEqualTo(10);
        // cancelling again changes nothing
        call(s, post("/api/v1/sales/" + saleA + "/cancel"), null).andExpect(status().isConflict());
        assertThat(stock(a)).isEqualTo(10);
        // the ledger keeps the trail: the sale and its reversal, both linked to the order
        assertThat(jdbc.queryForList("SELECT kind || ':' || quantity FROM stock_movements WHERE order_id = ?::uuid ORDER BY created_at", String.class, saleA))
                .containsExactly("SALE:-3", "SALE_CANCELED:3");

        // sold without stock control, control turned on later: cancelling does not invent units
        String b = product(s, "Produto B", 1000, "BRL", false, 0, null);
        String saleB = JsonPath.read(body(call(s, post("/api/v1/sales"), """
                {"items":[{"productId":"%s","quantity":2}],"paymentMethod":"CASH","salesChannel":"STORE"}""".formatted(b), "pos-" + UUID.randomUUID())
                .andExpect(status().isOk())), "$.orderId");
        setTracking(s, b, "Produto B", true);
        call(s, post("/api/v1/products/" + b + "/stock"), "{\"kind\":\"PURCHASE\",\"quantity\":5}").andExpect(status().isOk());
        assertThat(stock(b)).isEqualTo(5);
        call(s, post("/api/v1/sales/" + saleB + "/cancel"), null).andExpect(status().isOk());
        assertThat(stock(b)).isEqualTo(5);
        assertThat(count("SELECT count(*) FROM stock_movements WHERE order_id = ?::uuid", saleB)).isZero();
        call(s, post("/api/v1/sales/" + saleB + "/cancel"), null).andExpect(status().isConflict());
        assertThat(stock(b)).isEqualTo(5);

        // another store can neither see nor cancel this sale
        var other = store();
        call(other, post("/api/v1/sales/" + saleA + "/cancel"), null).andExpect(status().isNotFound());
        call(other, get("/api/v1/sales/" + saleA), null).andExpect(status().isNotFound());
    }

    // ------------------------------------------------------------------ 3. message consent at the counter

    List<String> consentsOf(String contactId) {
        return jdbc.queryForList("SELECT channel || ':' || purpose || ':' || status FROM contact_consents WHERE contact_id = ?::uuid ORDER BY 1", String.class, contactId);
    }

    @Test
    void messageConsentFollowsTheExplicitChoiceForThatCustomer() throws Exception {
        var s = store();
        int sentBefore = TestProviders.SENT.size();
        // Maria agrees to purchase notices and reminders on WhatsApp — only that is recorded (no offers)
        String maria = JsonPath.read(body(call(s, post("/api/v1/sales"), """
                {"customer":{"name":"Maria","phone":"(11) 91234-3333"},"amountMinor":5000,"paymentMethod":"PIX","salesChannel":"STORE",
                 "alertConsents":["WHATSAPP"],"alertPurposes":["TRANSACTIONAL","SERVICE_REMINDER"]}""", "pos-" + UUID.randomUUID())
                .andExpect(status().isOk())), "$.contactId");
        assertThat(consentsOf(maria)).containsExactly("WHATSAPP:SERVICE_REMINDER:GRANTED", "WHATSAPP:TRANSACTIONAL:GRANTED");
        assertThat(count("SELECT count(*) FROM consent_evidence e JOIN contact_consents c ON c.id = e.consent_id WHERE c.contact_id = ?::uuid AND e.source = 'SALES_REGISTRY'",
                maria)).isEqualTo(2);

        // João is served next and does not agree to anything: the sale goes through, no consent is written for him
        String joao = JsonPath.read(body(call(s, post("/api/v1/sales"), """
                {"customer":{"name":"João","phone":"(11) 91234-4444","email":"joao@example.com"},"amountMinor":3000,"paymentMethod":"CASH","salesChannel":"STORE"}""",
                "pos-" + UUID.randomUUID()).andExpect(status().isOk())), "$.contactId");
        assertThat(consentsOf(joao)).isEmpty();
        // channels without purposes (the old "accepts alerts" payload) are refused instead of granting every purpose
        call(s, post("/api/v1/sales"), """
                {"contactId":"%s","amountMinor":1000,"paymentMethod":"CASH","salesChannel":"STORE","alertConsents":["WHATSAPP"]}""".formatted(joao))
                .andExpect(status().isBadRequest());
        assertThat(consentsOf(joao)).isEmpty();

        // a later sale without a new decision keeps Maria's consents as they were
        call(s, post("/api/v1/sales"), """
                {"contactId":"%s","amountMinor":2000,"paymentMethod":"PIX","salesChannel":"STORE"}""".formatted(maria), "pos-" + UUID.randomUUID())
                .andExpect(status().isOk()).andExpect(jsonPath("$.consentNotGranted.length()").value(0));
        assertThat(consentsOf(maria)).containsExactly("WHATSAPP:SERVICE_REMINDER:GRANTED", "WHATSAPP:TRANSACTIONAL:GRANTED");

        // a withdrawal on record is respected: ticking offers again at the counter does not override it
        consents.set(s.t().orgId(), UUID.fromString(maria), "WHATSAPP", "MARKETING", "WITHDRAWN", null,
                new ConsentService.Evidence("INBOUND_STOP", "consumer", null, null, null, null, Instant.now()));
        call(s, post("/api/v1/sales"), """
                {"contactId":"%s","amountMinor":2000,"paymentMethod":"PIX","salesChannel":"STORE","alertConsents":["WHATSAPP"],"alertPurposes":["MARKETING"]}"""
                .formatted(maria), "pos-" + UUID.randomUUID())
                .andExpect(status().isOk()).andExpect(jsonPath("$.consentNotGranted[0].reason").value("WITHDRAWN"));
        assertThat(consentsOf(maria)).contains("WHATSAPP:MARKETING:WITHDRAWN");

        // a suppressed address (unsubscribe/STOP) gets no promotional consent; service messages are still granted
        jdbc.update("INSERT INTO suppression_list (id, organization_id, channel, address, reason, scope) VALUES (?,?, 'EMAIL', 'joao@example.com', 'UNSUBSCRIBED', 'MARKETING')",
                Ids.newId(), s.t().orgId());
        call(s, post("/api/v1/sales"), """
                {"contactId":"%s","amountMinor":1000,"paymentMethod":"CASH","salesChannel":"STORE","alertConsents":["EMAIL"],"alertPurposes":["MARKETING","TRANSACTIONAL"]}"""
                .formatted(joao), "pos-" + UUID.randomUUID())
                .andExpect(status().isOk()).andExpect(jsonPath("$.consentNotGranted[0].purpose").value("MARKETING"))
                .andExpect(jsonPath("$.consentNotGranted[0].reason").value("SUPPRESSED"));
        assertThat(consentsOf(joao)).containsExactly("EMAIL:TRANSACTIONAL:GRANTED");

        // anonymous buyer: revenue and stock move; no contact, consent, event or message is created
        String beer = product(s, "Cerveja", 1000, "BRL", true, 5, null);
        long contactsBefore = count("SELECT count(*) FROM contacts WHERE organization_id = ?::uuid", s.org());
        long consentsBefore = count("SELECT count(*) FROM contact_consents WHERE organization_id = ?::uuid", s.org());
        long eventsBefore = count("SELECT count(*) FROM contact_events WHERE organization_id = ?::uuid", s.org());
        long messagesBefore = count("SELECT count(*) FROM messages WHERE organization_id = ?::uuid", s.org());
        call(s, post("/api/v1/sales"), """
                {"items":[{"productId":"%s","quantity":1}],"paymentMethod":"CASH","salesChannel":"STORE","alertConsents":[],"alertPurposes":[]}""".formatted(beer),
                "pos-" + UUID.randomUUID()).andExpect(status().isOk()).andExpect(jsonPath("$.contactId").doesNotExist());
        assertThat(stock(beer)).isEqualTo(4);
        assertThat(count("SELECT count(*) FROM contacts WHERE organization_id = ?::uuid", s.org())).isEqualTo(contactsBefore);
        assertThat(count("SELECT count(*) FROM contact_consents WHERE organization_id = ?::uuid", s.org())).isEqualTo(consentsBefore);
        assertThat(count("SELECT count(*) FROM contact_events WHERE organization_id = ?::uuid", s.org())).isEqualTo(eventsBefore);
        assertThat(count("SELECT count(*) FROM messages WHERE organization_id = ?::uuid", s.org())).isEqualTo(messagesBefore);
        call(s, get("/api/v1/sales/summary"), null).andExpect(jsonPath("$.sales").value(6)).andExpect(jsonPath("$.totalMinor").value(5000 + 3000 + 2000 + 2000 + 1000 + 1000));
        // the counter itself never sends anything (sending is the automations' job, under the consent rules)
        assertThat(TestProviders.SENT.size()).isEqualTo(sentBefore);
    }

    // ------------------------------------------------------------------ 4. money never mixes currencies

    @Test
    void summariesKeepEachCurrencyApart() throws Exception {
        var s = store();
        call(s, post("/api/v1/sales"), "{\"amountMinor\":10000,\"currency\":\"BRL\",\"paymentMethod\":\"PIX\",\"salesChannel\":\"STORE\"}").andExpect(status().isOk());
        call(s, post("/api/v1/sales"), "{\"amountMinor\":10000,\"currency\":\"USD\",\"paymentMethod\":\"CARD\",\"salesChannel\":\"ONLINE\"}").andExpect(status().isOk());
        String canceled = JsonPath.read(body(call(s, post("/api/v1/sales"), "{\"amountMinor\":5000,\"currency\":\"BRL\",\"paymentMethod\":\"CASH\",\"salesChannel\":\"STORE\"}")
                .andExpect(status().isOk())), "$.orderId");
        call(s, post("/api/v1/sales/" + canceled + "/cancel"), null).andExpect(status().isOk());

        call(s, get("/api/v1/sales/summary"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.multiCurrency").value(true))
                .andExpect(jsonPath("$.totalMinor").doesNotExist()).andExpect(jsonPath("$.currency").doesNotExist())
                .andExpect(jsonPath("$.sales").value(2)).andExpect(jsonPath("$.canceled").value(1))
                .andExpect(jsonPath("$.byCurrency.length()").value(2))
                .andExpect(jsonPath("$.byCurrency[0].currency").value("BRL")).andExpect(jsonPath("$.byCurrency[0].totalMinor").value(10000))
                .andExpect(jsonPath("$.byCurrency[0].averageTicketMinor").value(10000)).andExpect(jsonPath("$.byCurrency[0].byPayment.PIX").value(10000))
                .andExpect(jsonPath("$.byCurrency[0].byPayment.CASH").doesNotExist())
                .andExpect(jsonPath("$.byCurrency[1].currency").value("USD")).andExpect(jsonPath("$.byCurrency[1].totalMinor").value(10000))
                .andExpect(jsonPath("$.byCurrency[1].byChannel.ONLINE").value(10000));

        // a store with a single currency keeps the simple reading
        var single = store();
        call(single, post("/api/v1/sales"), "{\"amountMinor\":10000,\"paymentMethod\":\"PIX\",\"salesChannel\":\"STORE\"}").andExpect(status().isOk());
        call(single, post("/api/v1/sales"), "{\"amountMinor\":5000,\"paymentMethod\":\"CASH\",\"salesChannel\":\"WHATSAPP\"}").andExpect(status().isOk());
        call(single, get("/api/v1/sales/summary"), null)
                .andExpect(jsonPath("$.multiCurrency").value(false)).andExpect(jsonPath("$.currency").value("BRL"))
                .andExpect(jsonPath("$.totalMinor").value(15000)).andExpect(jsonPath("$.averageTicketMinor").value(7500))
                .andExpect(jsonPath("$.byChannel.WHATSAPP").value(5000)).andExpect(jsonPath("$.canceled").value(0));
        // an empty period reads as zero in the store's currency
        call(store(), get("/api/v1/sales/summary"), null).andExpect(jsonPath("$.currency").value("BRL")).andExpect(jsonPath("$.totalMinor").value(0));

        // stock value: one figure per currency
        product(s, "Vinho importado", 10000, "USD", true, 2, null);
        product(s, "Cerveja", 1000, "BRL", true, 3, null);
        call(s, get("/api/v1/stock/summary"), null).andExpect(jsonPath("$.multiCurrency").value(true))
                .andExpect(jsonPath("$.valueAtPriceMinor").doesNotExist()).andExpect(jsonPath("$.units").value(5))
                .andExpect(jsonPath("$.byCurrency[0].currency").value("BRL")).andExpect(jsonPath("$.byCurrency[0].valueAtPriceMinor").value(3000))
                .andExpect(jsonPath("$.byCurrency[1].currency").value("USD")).andExpect(jsonPath("$.byCurrency[1].valueAtPriceMinor").value(20000));
        product(single, "Cerveja", 1000, "BRL", true, 3, null);
        call(single, get("/api/v1/stock/summary"), null).andExpect(jsonPath("$.multiCurrency").value(false))
                .andExpect(jsonPath("$.currency").value("BRL")).andExpect(jsonPath("$.valueAtPriceMinor").value(3000));
    }

    // ------------------------------------------------------------------ 5. whole catalogue and whole history

    @Test
    void theCounterReachesTheWholeCatalogueAndTheHistoryEveryPage() throws Exception {
        var s = store();
        UUID org = s.t().orgId();
        // 1,001 active products; the one scanned sorts after the first 1,000
        List<Object[]> rows = new ArrayList<>();
        for (int i = 0; i < 1000; i++) rows.add(new Object[]{Ids.newId(), org, "Produto %04d".formatted(i), 100L, "BRL", "789%010d".formatted(i)});
        jdbc.batchUpdate("INSERT INTO products (id, organization_id, name, price_minor, currency, barcode) VALUES (?,?,?,?,?,?)", rows);
        String last = product(s, "Zz último produto", 4200, "BRL", true, 3, "7890000099999");
        call(s, get("/api/v1/products"), null).andExpect(jsonPath("$.length()").value(1000))
                .andExpect(jsonPath("$[?(@.id == '" + last + "')]").isEmpty());
        call(s, get("/api/v1/products/lookup?code=7890000099999"), null).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(last));
        call(s, get("/api/v1/products?q={q}&limit=20", "zz último"), null).andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].id").value(last));
        call(s, get("/api/v1/products?limit=600&offset=600"), null).andExpect(jsonPath("$.length()").value(401)).andExpect(jsonPath("$[400].id").value(last));
        call(s, get("/api/v1/products/lookup?code=0000000000000"), null).andExpect(status().isNotFound());
        call(s, get("/api/v1/products?q={q}", "100%"), null).andExpect(jsonPath("$.length()").value(0)); // '%' is literal, not a wildcard
        // the scanned product enters the cart once and sells normally
        call(s, post("/api/v1/sales"), """
                {"items":[{"productId":"%s","quantity":1}],"paymentMethod":"PIX","salesChannel":"STORE"}""".formatted(last), "pos-" + UUID.randomUUID())
                .andExpect(status().isOk()).andExpect(jsonPath("$.totalMinor").value(4200));
        assertThat(stock(last)).isEqualTo(2);
        // another store cannot find it
        call(store(), get("/api/v1/products/lookup?code=7890000099999"), null).andExpect(status().isNotFound());

        // 1,001 more sales yesterday, many in the same second (ties), all reachable page by page in a stable order
        ZoneId zone = ZoneId.of("America/Sao_Paulo");
        LocalDate day = LocalDate.now(zone).minusDays(1);
        Instant base = day.atTime(10, 0).atZone(zone).toInstant();
        List<Object[]> orders = new ArrayList<>();
        UUID oldest = null;
        for (int i = 0; i < 1001; i++) {
            UUID id = Ids.newId();
            if (i == 0) oldest = id;
            orders.add(new Object[]{id, org, "seed:" + i, i == 0 ? 7777L : 100L, "BRL", Timestamp.from(i == 0 ? base.minusSeconds(3600) : base.plusSeconds(i / 50))});
        }
        jdbc.batchUpdate("""
                INSERT INTO orders (id, organization_id, external_id, status, amount_minor, currency, source, occurred_at, sales_channel, payment_method)
                VALUES (?,?,?, 'COMPLETED', ?,?, 'MANUAL', ?, 'STORE', 'CASH')""", orders);
        String range = "from=" + day + "&to=" + day;
        Set<String> seen = new LinkedHashSet<>();
        String cursor = "";
        for (int page = 0; page < 10; page++) {
            String r = body(call(s, get("/api/v1/sales?" + range + "&limit=400" + cursor), null).andExpect(status().isOk()));
            List<String> ids = JsonPath.read(r, "$[*].id");
            if (ids.isEmpty()) break;
            for (String id : ids) assertThat(seen.add(id)).as("no row repeats across pages").isTrue();
            List<String> at = JsonPath.read(r, "$[*].occurredAt");
            cursor = "&beforeOccurredAt=" + at.getLast() + "&beforeId=" + ids.getLast();
        }
        assertThat(seen).hasSize(1001);
        assertThat(seen.stream().toList().getLast()).isEqualTo(oldest.toString());
        call(s, get("/api/v1/sales/" + oldest), null).andExpect(status().isOk()).andExpect(jsonPath("$.totalMinor").value(7777));
        // filters still apply with pages
        call(s, get("/api/v1/sales?" + range + "&status=CANCELED&limit=10"), null).andExpect(jsonPath("$.length()").value(0));
        call(s, get("/api/v1/sales?" + range + "&beforeId=" + oldest), null).andExpect(status().isBadRequest()); // half a cursor
    }

    // ------------------------------------------------------------------ isolation of the idempotency keys

    @Test
    void idempotencyKeysBelongToOneStore() throws Exception {
        var a = store();
        var b = store();
        String key = "pos-" + UUID.randomUUID();
        String sale = "{\"amountMinor\":1500,\"paymentMethod\":\"PIX\",\"salesChannel\":\"STORE\"}";
        String fromA = JsonPath.read(body(call(a, post("/api/v1/sales"), sale, key).andExpect(status().isOk())), "$.orderId");
        // the same key in another store is another store's sale — never a replay of (or a leak from) store A
        String fromB = body(call(b, post("/api/v1/sales"), sale, key).andExpect(status().isOk()).andExpect(jsonPath("$.replayed").value(false)));
        assertThat((String) JsonPath.read(fromB, "$.orderId")).isNotEqualTo(fromA);
        call(b, get("/api/v1/sales/" + fromA), null).andExpect(status().isNotFound());
    }
}
