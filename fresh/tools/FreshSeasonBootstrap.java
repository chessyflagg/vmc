package io.wasteland.progression;
import io.wasteland.progression.season.*;
import io.wasteland.progression.season.SeasonMigrationService.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;

/** Fresh world seed: use the existing migration transaction with demonstrably zero old state. */
public final class FreshSeasonBootstrap {
  private static void require(boolean b,String m){if(!b)throw new IllegalStateException(m);}
  static final String MIGRATION="fresh-c1-v1";
  public static void main(String[] args)throws Exception{
    require(args.length==3 && Set.of("prepare-empty","activate-empty").contains(args[0]),"prepare-empty|activate-empty <fresh-root> <approved-catalog-SHA>");
    Path root=Path.of(args[1]).toRealPath();
    require(Files.isRegularFile(root.resolve(".VMC-FRESH-ONLY"),LinkOption.NOFOLLOW_LINKS) &&
      Files.readString(root.resolve(".VMC-FRESH-ONLY")).strip().equals("VMC-FRESH-C1-STATIC"),"not an explicitly staged fresh root");
    require(Files.isRegularFile(root.resolve("fresh-stage.json"),LinkOption.NOFOLLOW_LINKS),"missing fresh stage");
    require(!Files.exists(root.resolve(".P3-QA-ONLY")),"refuse QA fixture");
    Path data=root.resolve("plugins/WastelandProgression").toRealPath();
    require(data.startsWith(root)&&!data.equals(root),"invalid fresh plugin directory");
    Path folder=data.resolve("p3-season");
    require(args[2].matches("[a-f0-9]{64}"),"catalog SHA");
    var catalog=ApprovedSeasonRewardCatalog.loadPinned(folder.resolve("approved-rewards.json"),args[2]);
    if(args[0].equals("activate-empty")){activate(root,data,catalog);return;}
    require(!Files.exists(root.resolve("world")) && (!Files.exists(root.resolve("wasteland")) ||
        (Files.isRegularFile(root.resolve("fresh-scene.ready")) && Files.readString(root.resolve("fresh-scene.ready")).strip().equals("VMC-FRESH-SCENE-READY"))),"refuse world not provisioned by fresh scene");
    try(var stream=Files.list(data)){
      require(stream.noneMatch(f->f.getFileName().toString().matches("(?i).*(?:\\.ledger|\\.properties|\\.manifest|\\.pointer|\\.release|\\.lock)$")||
            Set.of("entry-hints.tsv","feedback-private.json","p3-public-world.json").contains(f.getFileName().toString())),"existing runtime or activation state");
    }
    var rules=P3PhysicalCatalogPreflight.compile(folder);
    require(rules.size()==16,"16 chapters required");
    for(var r:rules.values()) catalog.verifyFrozenChapter(r.withRewardOverlay(ChapterRewardOverlay.bind(r,catalog.chapter(r.chapterId()).canonicalOverlayJson())));
    System.out.println("FRESH_CATALOG_16_VERIFIED "+catalog.catalogSha256());
    Path tsv=data.resolve("campaign.tsv"),camp=data.resolve("campaign-v3.properties"),
         p2a=data.resolve("p2a-rewards.ledger"),region=data.resolve("regions-v1.properties");
    var plan=LegacyFormatReader.readCampaignPlan(tsv);
    // Exactly the default empty schema, no count/contrib/receipts/identities.
    Files.writeString(camp,"schema=3\nfingerprint="+plan.fingerprint()+"\nera=0\ntransition=NONE\npaused=false\n",
       StandardCharsets.UTF_8,StandardOpenOption.CREATE_NEW);
    try(var old=P2AReceiptLedger.createNew(p2a)){}
    Files.writeString(region,"schema=1\nglobal.paused=false\n",StandardCharsets.UTF_8,StandardOpenOption.CREATE_NEW);
    var svc=new SeasonMigrationService(data,tsv,camp,p2a,region,MIGRATION,catalog.seasonId());
    var policy=new CompensationPolicy("fresh-no-old-progress-v1",Map.of(),Map.of());
    var preview=svc.dryRunPreview(policy);
    require(preview.readyToFreeze()&&!preview.airdropDecisionRequired()&&preview.blockers().isEmpty()
       &&preview.completedChapters().isEmpty()&&preview.plannedCompensations().isEmpty()&&preview.totalPlannedItems().isEmpty(),"not zero-state clean migration");
    svc.freeze(CrashPoint.NONE,catalog);svc.settle(policy,CrashPoint.NONE);svc.commit(rules.get(1),CrashPoint.NONE,catalog);
    require(svc.currentPhase()==MigrationPhase.COMMITTED,"expected fresh committed phase");
    // Do not resume or write production release until world/difficulty/scene validation and owner authorization.
    try(var s=SeasonLedger.openExisting(svc.newSeasonPath(),catalog.seasonId())){
      require(s.isChapterOpen(1)&&!s.isChapterCompleted(1)&&s.trackedChapters().size()==1,"new state not C1-only");
      catalog.verifyLedger(s);
    }
    require(!Files.exists(data.resolve(SeasonPluginGate.PRODUCTION_RELEASE_FILE)),"production activation marker must not exist");
    System.out.println("FRESH_EMPTY_C1_PREPARED, not RESUMED, not production-active. No historical compensation.");
  }
  private static void activate(Path root,Path data,ApprovedSeasonRewardCatalog catalog)throws Exception{
    require(Files.isDirectory(root.resolve("wasteland"))&&Files.isRegularFile(root.resolve("fresh-scene.ready"))&&
      Files.readString(root.resolve("fresh-scene.ready")).strip().equals("VMC-FRESH-SCENE-READY"),"scene must be provisioned and stopped first");
    require(!Files.exists(data.resolve(SeasonPluginGate.PRODUCTION_RELEASE_FILE)),"activation already exists");
    var svc=new SeasonMigrationService(data,data.resolve("campaign.tsv"),data.resolve("campaign-v3.properties"),data.resolve("p2a-rewards.ledger"),data.resolve("regions-v1.properties"),MIGRATION,catalog.seasonId());
    require(svc.currentPhase()==MigrationPhase.COMMITTED,"needs fresh COMMITTED state");
    var preview=svc.dryRunPreview(new CompensationPolicy("fresh-no-old-progress-v1",Map.of(),Map.of()));
    require(preview.readyToFreeze()&&preview.completedChapters().isEmpty()&&preview.plannedCompensations().isEmpty(),"legacy input not clean zero-state");
    try(var old=SeasonLedger.openExisting(svc.newSeasonPath(),catalog.seasonId())){
      require(old.isChapterOpen(1)&&!old.isChapterCompleted(1)&&old.trackedChapters().size()==1,"not new C1 state");
      catalog.verifyLedger(old);
    }
    svc.resume(true);
    var kv=new TreeMap<String,String>();
    kv.put("status",SeasonPluginGate.PRODUCTION_RELEASE_STATUS_APPROVED);
    kv.put("confirmation",SeasonPluginGate.PRODUCTION_RELEASE_CONFIRMATION);
    kv.put("seasonId",catalog.seasonId());kv.put("migrationId",MIGRATION);
    kv.put("approvedBy","fresh-instance-initializer");kv.put("approvedAt",Instant.now().toString());
    kv.put("manifest.sha256",DurableCanonicalStore.sha256File(svc.manifestPath()));
    kv.put("reward.catalog.sha256",catalog.catalogSha256());
    try(var out=DurableCanonicalStore.createNew(data.resolve(SeasonPluginGate.PRODUCTION_RELEASE_FILE),CanonicalKV.encode(SeasonPluginGate.PRODUCTION_RELEASE_HEADER,kv))){}
    Properties properties=new Properties();try(var in=Files.newInputStream(root.resolve("server.properties"))){properties.load(in);}
    int port=Integer.parseInt(properties.getProperty("server-port","25565"));
    try(var br=SeasonPluginGate.evaluateStartup(root,port,false,true,data,data.resolve("campaign-v3.properties"),data.resolve("p2a-rewards.ledger"))){
      require(br.decision().isProductionSeasonActive(),"production gate refused: "+br.decision().detail());
    }
    System.out.println("FRESH_C1_ACTIVATION_GATE_PASS");
  }
}
