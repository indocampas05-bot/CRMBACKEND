package com.indocrm.indocrm.service;
import com.indocrm.indocrm.model.Call;
import java.util.Locale;
import java.util.Set;

public final class CallMetrics {
    private CallMetrics() {}
    public static String status(Call c) {
        return c.getCallStatus() == null ? "" : c.getCallStatus().trim().toLowerCase(Locale.ROOT);
    }
    public static boolean answered(Call c) {
        return (c.getDuration() != null && c.getDuration() > 0) ||
            Set.of("connected", "on_hold").contains(status(c));
    }
    public static boolean real(Call c) {
        return !"outcome_only".equals(status(c)) && (answered(c) ||
            !Set.of("failed", "cancelled", "pending", "initiated", "dispatched").contains(status(c)));
    }
    public static boolean missed(Call c) {
        return real(c) && !answered(c) && Set.of("no_answer","not_answered","missed","busy","rejected","ended","completed").contains(status(c));
    }
}
