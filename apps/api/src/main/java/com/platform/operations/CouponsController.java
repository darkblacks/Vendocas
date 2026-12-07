package com.platform.operations;

import com.platform.billing.CouponService;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Control Center → API: discount coupons (including complimentary 100% coupons). Only the operator creates coupons;
 * merchants just type a code when subscribing. Authenticated with CONTROL_ADMIN_TOKEN (see {@link ControlAuth}); every
 * change is audited with the acting operator.
 */
@RestController
@RequestMapping("/internal/commercial/coupons")
public class CouponsController {
    private final ControlAuth auth;
    private final CouponService coupons;

    public CouponsController(ControlAuth auth, CouponService coupons) {
        this.auth = auth;
        this.coupons = coupons;
    }

    @GetMapping
    public ResponseEntity<?> list(@RequestHeader(value = ControlAuth.TOKEN_HEADER, required = false) String token) {
        var r = auth.reject(token);
        if (r.isPresent()) return r.get();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(coupons.list());
    }

    @PostMapping
    public ResponseEntity<?> create(@RequestHeader(value = ControlAuth.TOKEN_HEADER, required = false) String token,
                                    @RequestHeader(value = ControlAuth.ACTOR_HEADER, required = false) String actorHeader,
                                    @RequestBody CouponService.CreateCoupon in) {
        var r = auth.reject(token);
        if (r.isPresent()) return r.get();
        String actor = ControlAuth.actor(actorHeader);
        var c = coupons.create(in, actor);
        auth.audit(actor, "coupon.created", "coupon", c.id(), details(c));
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(c);
    }

    @PutMapping("/{id}")
    public ResponseEntity<?> update(@RequestHeader(value = ControlAuth.TOKEN_HEADER, required = false) String token,
                                    @RequestHeader(value = ControlAuth.ACTOR_HEADER, required = false) String actorHeader,
                                    @PathVariable UUID id, @RequestBody CouponService.UpdateCoupon in) {
        var r = auth.reject(token);
        if (r.isPresent()) return r.get();
        String actor = ControlAuth.actor(actorHeader);
        var c = coupons.update(id, in);
        auth.audit(actor, "coupon.updated", "coupon", c.id(), details(c));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(c);
    }

    @GetMapping("/{id}/redemptions")
    public ResponseEntity<?> redemptions(@RequestHeader(value = ControlAuth.TOKEN_HEADER, required = false) String token, @PathVariable UUID id) {
        var r = auth.reject(token);
        if (r.isPresent()) return r.get();
        coupons.get(id);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(coupons.redemptions(id));
    }

    private static Map<String, Object> details(CouponService.Coupon c) {
        Map<String, Object> d = new HashMap<>();
        d.put("code", c.code());
        d.put("percentOff", c.percentOff());
        d.put("plans", c.planCodes().isEmpty() ? "ALL" : String.join(",", c.planCodes()));
        d.put("active", c.active());
        if (c.maxRedemptions() != null) d.put("maxRedemptions", c.maxRedemptions());
        return d;
    }
}
