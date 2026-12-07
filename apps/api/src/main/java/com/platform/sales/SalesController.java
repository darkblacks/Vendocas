package com.platform.sales;

import com.platform.security.RequiresPermission;
import com.platform.security.TenantContext;
import com.platform.shared.api.ApiException;
import com.platform.tenants.Permission;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

import java.time.*;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Sales Registry endpoints (web and mobile "+ Venda"). Requires the SALES_REGISTRY plan feature. */
@RestController
@RequestMapping("/api/v1")
@org.springframework.validation.annotation.Validated
@Tag(name = "sales")
public class SalesController {
    private final SalesService sales;
    private final ProductService products;
    private final JdbcTemplate jdbc;

    public SalesController(SalesService sales, ProductService products, JdbcTemplate jdbc) {
        this.sales = sales;
        this.products = products;
        this.jdbc = jdbc;
    }

    /**
     * Registers a sale. Send an {@code Idempotency-Key} (8–100 of A-Z a-z 0-9 _ -) per sale attempt and the same key when
     * resending after a lost response: the API then returns the sale already registered ({@code replayed=true}) instead of
     * a second one; the same key with different data is a 409.
     */
    @PostMapping("/sales")
    @RequiresPermission(Permission.CONTACTS_WRITE)
    public SalesService.SaleResult register(@Valid @RequestBody SalesService.SaleInput in,
                                            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        var t = TenantContext.current();
        return sales.register(t.orgId(), t.userId(), in, idempotencyKey == null || idempotencyKey.isBlank() ? null : idempotencyKey.trim());
    }

    /**
     * Sales of a day (default: today in the store's time zone) or of a [from, to) range given as dates, newest first.
     * Pages: {@code limit} (1–1000, default 1000) and, for the next page, the last row's {@code beforeOccurredAt} +
     * {@code beforeId} (stable order by occurredAt, id).
     */
    @GetMapping("/sales")
    @RequiresPermission(Permission.CONTACTS_READ)
    public List<SalesService.SaleView> list(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to,
                                            @RequestParam(required = false) String salesChannel,
                                            @RequestParam(required = false) @jakarta.validation.constraints.Pattern(regexp = "COMPLETED|CANCELED") String status,
                                            @RequestParam(required = false) String q,
                                            @RequestParam(required = false) Instant beforeOccurredAt, @RequestParam(required = false) UUID beforeId,
                                            @RequestParam(defaultValue = "1000") @jakarta.validation.constraints.Min(1) @jakarta.validation.constraints.Max(1000) int limit) {
        UUID org = TenantContext.current().orgId();
        Instant[] range = range(org, from, to);
        return sales.list(org, range[0], range[1], salesChannel, status, q, beforeOccurredAt, beforeId, limit);
    }

    @GetMapping("/sales/{id}")
    @RequiresPermission(Permission.CONTACTS_READ)
    public SalesService.SaleDetail detail(@PathVariable UUID id) {
        return sales.detail(TenantContext.current().orgId(), id);
    }

    /** Cancelling a sale is a manager's decision (owner or admin): it changes the totals and puts the units back in stock. */
    @PostMapping("/sales/{id}/cancel")
    @RequiresPermission(Permission.ORG_MANAGE)
    public SalesService.SaleDetail cancel(@PathVariable UUID id, @Valid @RequestBody(required = false) SalesService.CancelInput in) {
        var t = TenantContext.current();
        return sales.cancel(t.orgId(), t.userId(), id, in);
    }

    /** Units, revenue and margin per product in the period (catalogue plans). */
    @GetMapping("/sales/by-product")
    @RequiresPermission(Permission.REPORTS_READ)
    public List<ProductService.ProductSales> byProduct(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        UUID org = TenantContext.current().orgId();
        Instant[] range = range(org, from, to);
        return products.salesByProduct(org, range[0], range[1]);
    }

    @GetMapping("/sales/summary")
    @RequiresPermission(Permission.REPORTS_READ)
    public SalesService.SalesSummary summary(@RequestParam(required = false) LocalDate from, @RequestParam(required = false) LocalDate to) {
        UUID org = TenantContext.current().orgId();
        Instant[] range = range(org, from, to);
        return sales.summary(org, range[0], range[1]);
    }

    private Instant[] range(UUID org, LocalDate from, LocalDate to) {
        ZoneId zone = ZoneId.of(jdbc.queryForObject("SELECT time_zone FROM organizations WHERE id = ?", String.class, org));
        LocalDate f = from == null ? LocalDate.now(zone) : from;
        LocalDate t = to == null ? f : to;
        if (t.isBefore(f)) throw ApiException.badRequest("'to' must not be before 'from'");
        if (Duration.between(f.atStartOfDay(), t.atStartOfDay()).toDays() > 366) throw ApiException.badRequest("Range limited to one year");
        return new Instant[]{f.atStartOfDay(zone).toInstant(), t.plusDays(1).atStartOfDay(zone).toInstant()};
    }
}
