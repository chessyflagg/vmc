package io.wasteland.progression;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

public final class P4IndustryInternalTest {
    private static void check(boolean pass, String desc) {
        if (!pass) throw new AssertionError(desc);
    }
    public static void main(String[] args) throws Exception {
        Map<String,Integer> supply=Map.of("COBBLESTONE",4);
        for(int i=0;i<4;i++) {
            supply=P4IndustryMilestones.consumeProof(supply,Map.of("COBBLESTONE",1));
            check(supply!=null,"real input proof, batch "+i);
        }
        check(supply.isEmpty(),"four inputs consumed");
        check(P4IndustryMilestones.consumeProof(supply,Map.of("COBBLESTONE",1))==null,"fifth input cannot be forged");
        check(P4IndustryMilestones.consumeProof(Map.of("COBBLESTONE",4),Map.of("STONE",1))==null,"other item cannot consume credit");
        check(P4IndustryMilestones.consumeProof(Map.of("COBBLESTONE",4),Map.of())==null,"empty recipe rejected");
        check("SF:COPPER_DUSTx1".equals(P4IndustryMilestones.matchTransfer(
                Map.of("SF:COPPER_DUST",4),Map.of("SF:COPPER_DUST",3),Map.of(),Map.of("SF:COPPER_DUST",1))),"exact equal cargo accepted");
        check(P4IndustryMilestones.matchTransfer(Map.of("COBBLESTONE",4),Map.of("COBBLESTONE",2),Map.of(),Map.of("COBBLESTONE",1))==null,"unequal stock change rejected");
        check(P4IndustryMilestones.matchTransfer(Map.of("COBBLESTONE",4),Map.of("COBBLESTONE",3),Map.of("IRON_ORE",1),Map.of("COBBLESTONE",1))==null,"other item removed rejected");
        check(P4IndustryMilestones.matchTransfer(Map.of("COBBLESTONE",4),Map.of("COBBLESTONE",3),Map.of(),Map.of("STONE",1))==null,"wrong material rejected");
        check(P4IndustryMilestones.matchTransfer(Map.of("COBBLESTONE",4),Map.of("COBBLESTONE",4),Map.of(),Map.of("COBBLESTONE",1))==null,"destination-only change rejected");
        Path p=Files.createTempDirectory("p4-industry-ledger-internal").resolve("milestones.ledger");
        String key="player.00000000-0000-0000-0000-000000000001.first_power.status";
        try(var ledger=P4IndustryLedger.open(p)) {
            ledger.putAll(Map.of(key,P4IndustryLedger.STATUS_AVAILABLE,"proof","power:ELECTRIC_FURNACE@1,2,3"));
            check(P4IndustryLedger.STATUS_AVAILABLE.equals(ledger.get(key)),"available stored");
            ledger.put(key,P4IndustryLedger.STATUS_IN_FLIGHT);
        }
        try(var ledger=P4IndustryLedger.open(p)) {
            check(P4IndustryLedger.STATUS_IN_FLIGHT.equals(ledger.get(key)),"in-flight persisted after restart");
            ledger.put(key,P4IndustryLedger.STATUS_DONE);
        }
        try(var ledger=P4IndustryLedger.open(p)) {
            check(P4IndustryLedger.STATUS_DONE.equals(ledger.get(key)),"done persisted after restart");
            check(ledger.fault().isEmpty(),"ledger healthy");
        }
        System.out.println("P4_INDUSTRY_INTERNAL_PASS input proofs, exact cargo delta, durable receipt states");
    }
}

