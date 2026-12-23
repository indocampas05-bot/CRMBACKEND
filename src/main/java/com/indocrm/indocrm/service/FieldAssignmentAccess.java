package com.indocrm.indocrm.service;
import java.util.Objects;

/** Scope for address corrections only; never grants permission to edit CRM master leads. */
public final class FieldAssignmentAccess {
    private FieldAssignmentAccess(){}
    public static boolean mayCorrect(boolean admin,boolean caller,String actor,String linkedCaller,boolean exactAssignment,boolean currentOrFuture){
        return exactAssignment&&currentOrFuture&&(admin||(caller&&actor!=null&&!actor.isBlank()&&Objects.equals(actor,linkedCaller)));
    }
    public static boolean mayUpdateMaster(boolean admin,boolean districtEligible,boolean leadExists){
        return leadExists&&(admin||districtEligible);
    }
}
