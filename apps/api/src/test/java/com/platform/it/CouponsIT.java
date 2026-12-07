package com.platform.it;

import com.platform.billing.EntitlementService;
import com.platform.support.Fixtures;
import com.platform.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Coupons: created only by the operator (Control Center, CONTROL_ADMIN_TOKEN); a 100% coupon activates the plan without
 * the payment provider; Brazilian informal businesses (no CNPJ/CPF) can open a store and use it.
 */
@TestPropertySource(properties = "CONTROL_ADMIN_TOKEN=" + CouponsIT.ADMIN)
class CouponsIT extends IntegrationTest {
    static final String ADMIN = "test-admin-token-coupons-0123456789abcdef";
    @Autowired MockMvc mvc;
    @Autowired Fixtures fx;
    @Autowired JdbcTemplate jdbc;
    @Autowired EntitlementService entitlements;

    MockHttpServletRequestBuilder as(MockHttpServletRequestBuilder b, Fixtures.Tenant t) {
        // one client address per store: the coupon endpoints are rate limited per IP (10/min)
        String ip = "10.9." + (t.orgId().hashCode() & 0xff) + "." + ((t.orgId().hashCode() >> 8) & 0xff);
        return b.header("Authorization", "Bearer " + t.token()).header("X-Organization-Id", t.orgId().toString()).contentType(MediaType.APPLICATION_JSON)
                .with(r -> { r.setRemoteAddr(ip); return r; });
    }

    MockHttpServletRequestBuilder control(MockHttpServletRequestBuilder b) {
        return b.header("X-Control-Admin-Token", ADMIN).header("X-Control-Actor", "owner@example.com").contentType(MediaType.APPLICATION_JSON);
    }

    String createCoupon(String json) throws Exception {
        var res = mvc.perform(control(post("/internal/commercial/coupons")).content(json)).andExpect(status().isCreated()).andReturn();
        return com.jayway.jsonpath.JsonPath.read(res.getResponse().getContentAsString(), "$.id");
    }

    @Test
    void onlyTheControlCenterManagesCoupons() throws Exception {
        mvc.perform(post("/internal/commercial/coupons").contentType(MediaType.APPLICATION_JSON).content("{\"code\":\"X123\",\"percentOff\":10}"))
                .andExpect(status().isUnauthorized());
        var t = fx.tenant("BR", "NONE", null);
        mvc.perform(as(post("/internal/commercial/coupons"), t).content("{\"code\":\"X123\",\"percentOff\":10}")).andExpect(status().isUnauthorized());
        createCoupon("{\"code\":\"dup-code\",\"percentOff\":10,\"stripeCouponId\":\"coupon_abc\"}");
        mvc.perform(control(post("/internal/commercial/coupons")).content("{\"code\":\"DUP-CODE\",\"percentOff\":20}")).andExpect(status().isConflict());
        mvc.perform(control(post("/internal/commercial/coupons")).content("{\"code\":\"BAD\",\"percentOff\":0}")).andExpect(status().isBadRequest());
        mvc.perform(control(post("/internal/commercial/coupons")).content("{\"code\":\"BAD2\",\"percentOff\":5,\"planCodes\":[\"NOPE\"]}"))
                .andExpect(status().isNotFound());
        mvc.perform(control(get("/internal/commercial/coupons"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[?(@.code == 'DUP-CODE')].percentOff").value(10));
    }

    @Test
    void masterCouponGivesAnyPlanForFreeToAStoreWithoutCnpj() throws Exception {
        String id = createCoupon("{\"code\":\"MESTRE-IT-1\",\"percentOff\":100,\"description\":\"Cupom mestre\"}");
        // Brazilian informal business: no CNPJ, no CPF
        var t = fx.tenant("BR", "NONE", null);
        assertThat(jdbc.queryForObject("SELECT tax_id_type FROM tax_profiles WHERE organization_id = ?", String.class, t.orgId())).isEqualTo("NONE");

        mvc.perform(as(post("/api/v1/billing/coupons/check"), t).content("{\"code\":\"mestre-it-1\",\"planCode\":\"ILIMITADO\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.percentOff").value(100)).andExpect(jsonPath("$.complimentary").value(true));
        mvc.perform(as(post("/api/v1/billing/subscription"), t).content("{\"planCode\":\"ILIMITADO\",\"method\":\"CARD\",\"couponCode\":\"mestre-it-1\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE")).andExpect(jsonPath("$.checkoutUrl").doesNotExist());

        var e = entitlements.of(t.orgId());
        assertThat(e.serviceActive()).isTrue();
        assertThat(e.planCode()).isEqualTo("ILIMITADO");
        // never touched the payment provider
        assertThat(jdbc.queryForObject("SELECT count(*) FROM billing_customers WHERE organization_id = ?", Long.class, t.orgId())).isZero();
        mvc.perform(as(get("/api/v1/billing/overview"), t)).andExpect(status().isOk())
                .andExpect(jsonPath("$.subscription.complimentary").value(true)).andExpect(jsonPath("$.subscription.couponCode").value("MES•••-1"))
                .andExpect(jsonPath("$.subscription.percentOff").value(100));

        // merchant-facing history: plain event kinds, never the coupon code
        mvc.perform(as(get("/api/v1/billing/subscription/history"), t)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].kind").value("STATUS_CHANGED")).andExpect(jsonPath("$[0].toStatus").value("ACTIVE"))
                .andExpect(jsonPath("$[1].kind").value("CREATED")).andExpect(jsonPath("$[1].planName").exists())
                .andExpect(jsonPath("$[*].reason").value(org.hamcrest.Matchers.everyItem(org.hamcrest.Matchers.not(org.hamcrest.Matchers.containsString("MESTRE-IT-1")))));

        // the master coupon covers every plan: switching is immediate and free
        mvc.perform(as(post("/api/v1/billing/subscription/change-plan"), t).content("{\"planCode\":\"ALERTA\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.planCode").value("ALERTA")).andExpect(jsonPath("$.pendingPlanCode").doesNotExist());

        mvc.perform(control(get("/internal/commercial/coupons/" + id + "/redemptions"))).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].organization_id").value(t.orgId().toString()));
        assertThat(jdbc.queryForObject("SELECT times_redeemed FROM coupons WHERE id = ?", Integer.class, UUID.fromString(id))).isEqualTo(1);

        // cancel ends the complimentary plan at once; a new subscription is possible afterwards
        mvc.perform(as(post("/api/v1/billing/subscription/cancel"), t)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("CANCELED"));
        assertThat(entitlements.of(t.orgId()).serviceActive()).isFalse();
        mvc.perform(as(post("/api/v1/billing/subscription"), t).content("{\"planCode\":\"ALERTA\",\"method\":\"CARD\",\"couponCode\":\"MESTRE-IT-1\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
    }

    @Test
    void invalidRestrictedAndExhaustedCouponsAreRefused() throws Exception {
        var t = fx.tenant("BR", "NONE", null);
        mvc.perform(as(post("/api/v1/billing/coupons/check"), t).content("{\"code\":\"DOES-NOT-EXIST\",\"planCode\":\"ALERTA\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        createCoupon("{\"code\":\"ONLY-ALERTA\",\"percentOff\":100,\"planCodes\":[\"ALERTA\"],\"maxRedemptions\":1}");
        mvc.perform(as(post("/api/v1/billing/coupons/check"), t).content("{\"code\":\"ONLY-ALERTA\",\"planCode\":\"ILIMITADO\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(as(post("/api/v1/billing/subscription"), t).content("{\"planCode\":\"ALERTA\",\"method\":\"CARD\",\"couponCode\":\"ONLY-ALERTA\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("ACTIVE"));
        // complimentary plan cannot move to a plan the coupon does not cover
        mvc.perform(as(post("/api/v1/billing/subscription/change-plan"), t).content("{\"planCode\":\"ILIMITADO\"}")).andExpect(status().isConflict());
        // exhausted (max 1 use)
        var other = fx.tenant("BR", "NONE", null);
        mvc.perform(as(post("/api/v1/billing/subscription"), other).content("{\"planCode\":\"ALERTA\",\"method\":\"CARD\",\"couponCode\":\"ONLY-ALERTA\"}"))
                .andExpect(status().isBadRequest());
        assertThat(entitlements.of(other.orgId()).serviceActive()).isFalse();

        // deactivated by the operator
        String off = createCoupon("{\"code\":\"TURNED-OFF\",\"percentOff\":100}");
        mvc.perform(control(put("/internal/commercial/coupons/" + off)).content("{\"active\":false}")).andExpect(status().isOk())
                .andExpect(jsonPath("$.active").value(false));
        mvc.perform(as(post("/api/v1/billing/coupons/check"), other).content("{\"code\":\"TURNED-OFF\",\"planCode\":\"ALERTA\"}"))
                .andExpect(status().isBadRequest());

        // a partial discount needs its Stripe coupon; never fall back to charging the full price
        createCoupon("{\"code\":\"HALF-NO-STRIPE\",\"percentOff\":50}");
        mvc.perform(as(post("/api/v1/billing/coupons/check"), other).content("{\"code\":\"HALF-NO-STRIPE\",\"planCode\":\"ALERTA\"}"))
                .andExpect(status().isConflict());
    }
}
