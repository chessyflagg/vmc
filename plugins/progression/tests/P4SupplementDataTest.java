package io.wasteland.progression;
public final class P4SupplementDataTest {
    public static void main(String[] args) {
        var spec=P4SupplementData.data();
        if(spec==null || spec.researchCosts().size()!=9 || spec.itemSettings().size()!=2 || spec.milestones().size()!=6)
            throw new AssertionError("P4 real packaged supplement must parse");
        if(spec.itemSettings().stream().anyMatch(s->s.from()>=s.to()))throw new AssertionError("Tool settings must be increases");
        System.out.println("P4_SUPPLEMENT_DATA_PASS");
    }
}
