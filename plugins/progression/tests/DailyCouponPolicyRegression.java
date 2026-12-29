package io.wasteland.progression;
import io.wasteland.progression.season.AccountEntitlementLedger.EntitlementKind;
import java.util.*;
public class DailyCouponPolicyRegression{
    public static void main(String[] args){
        if(!NativeDailyCouponService.GRANTS.equals(Map.of(EntitlementKind.TPA_COOLDOWN_COUPON,3L,EntitlementKind.PUBLIC_ROUTE_COUPON,3L)))throw new AssertionError("approved grant amount drift");
        String label=NativeDailyCouponService.grantLabel();
        if(!label.contains("TPA")||!label.contains("航线券")||!label.contains("×3"))throw new AssertionError(label);
        long ts=1800000000000L;
        UUID u=UUID.fromString("11111111-1111-1111-1111-111111111111");
        if(!NativeDailyCouponService.verifiedReceiptKey("daily_1_torch",u,ts,ts-1,ts).startsWith("daily-daily_1_torch-"))throw new AssertionError("receipt key drift");
        System.out.println("DAILY_SINGLE_SOURCE_POLICY_PASS");
    }
}