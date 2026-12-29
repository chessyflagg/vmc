package io.wasteland.progression.season;

import io.wasteland.progression.season.SeasonModels.*;
import io.wasteland.progression.season.SeasonMigrationService.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Standalone TEST ONLY seed. Empty QA target required; never changes an existing frozen chapter.
 * NO account ledger is created. Runtime must plan from the real settled SeasonLedger + live native cache.
 */
public final class LandQaFixtureBuilder {
    private static FrozenChapterRules rules(String sid, int ch) {
        return FrozenChapterRules.freeze(sid,1,ch,(ch-1)/4,ch==1?List.of():List.of(ch-1),
                List.of(new GoalSpec("synthetic_work",1,true,"visit",100,100)),Map.of("COAL",1))
                .withContentBindingUtf8("TEST_ONLY_SYNTHETIC_LAND_57","land-test/v1",
                        "{\"mode\":\"TEST_ONLY_SYNTHETIC\",\"rewardDefinition\":{\"landSharedPolicy\":\"p3-land-shared-v1\"}}");
    }
    public static void main(String[] args) throws Exception {
        if(args.length!=3)throw new IllegalArgumentException("LandQaFixtureBuilder <QA-root> <25579> <empty-data-dir>");
        String sid="qa_land_57", migration="qa_land_57";
        if(Integer.parseInt(args[1])!=SeasonPluginGate.ISOLATED_QA_PORT)
            throw new IllegalArgumentException("QA seed requires port 25579");
        Path data=QaSeasonFixtureBuilder.validateAndPrepareTargetDir(Path.of(args[0]),Integer.parseInt(args[1]),
                Path.of(args[2]),migration,sid);
        Path tsv=data.resolve("campaign.tsv"), campaign=data.resolve("campaign-v3.properties"),
                p2a=data.resolve("p2a-rewards.ledger"), region=data.resolve("regions-v1.properties");
        Files.writeString(tsv,"C|1|1|Synthetic land QA|\nG|1|old_visit|Synthetic|visit|0,70,0,8|1\n",StandardCharsets.UTF_8);
        var legacy=LegacyFormatReader.readCampaignPlan(tsv);
        Files.writeString(campaign,"schema=3\nfingerprint="+legacy.fingerprint()+"\nera=0\ntransition=NONE\npaused=false\n",StandardCharsets.UTF_8);
        Files.writeString(region,"schema=1\nglobal.paused=false\n",StandardCharsets.UTF_8);
        var service=new SeasonMigrationService(data,tsv,campaign,p2a,region,migration,sid);
        service.freeze(CrashPoint.NONE);
        service.settle(new CompensationPolicy("TEST_ONLY_SYNTHETIC_LAND_57",Map.of("WHITE_BANNER",1),Map.of("visit",1)),CrashPoint.NONE);
        service.commit(rules(sid,1),CrashPoint.NONE);
        service.resume(true);
        try(var s=SeasonLedger.openExisting(data.resolve("season-"+sid+"-v1.ledger"),sid)) {
            for(int ch=1;ch<=5;ch++) {
                if(ch==5) {
                    if(!s.requestEraAdvance(QaSeasonFixtureBuilder.QA_P3_WARP1)||!s.beginApplyEraAdvance()
                            ||!s.confirmEraAdvance(0,true))throw new IllegalStateException("synthetic era transition rejected");
                }
                if(ch>1)s.openChapter(rules(sid,ch));
                s.creditBatch(List.of(
                        new EventCredit(ch,"synthetic_work",QaSeasonFixtureBuilder.QA_P3_WARP1,"qa57:a:"+ch,60),
                        new EventCredit(ch,"synthetic_work",QaSeasonFixtureBuilder.QA_P3_WARP2,"qa57:b:"+ch,40)));
                if(!s.isChapterCompleted(ch))throw new IllegalStateException("synthetic completion missing");
            }
        }
        System.out.println("LAND_QA_SYNTHETIC_SEED_CREATED season="+sid+" completed=1..5 accountLedger=ABSENT");
    }
}
