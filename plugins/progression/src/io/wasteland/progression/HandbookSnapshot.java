package io.wasteland.progression;

import java.util.*;

/** Immutable on-demand read-only snapshot rendered by CampaignMenu. Zero business state persisted. */
final class HandbookSnapshot {
    record QuestCard(String id, String name, String status, String hint, boolean active, boolean completed) {}

    record CampaignSummary(
            int era,
            int difficulty,
            boolean active,
            boolean paused,
            boolean readyToAdvance,
            String transition,
            int doneChapters,
            int totalChapters,
            boolean hasAnyHonor,
            boolean hasContribution,
            String selectedTitle,
            List<String> claimableIds) {}

    record QuestsSummary(
            boolean available,
            boolean doneVol01,
            boolean doneVol16,
            boolean doneVol17,
            boolean doneVol04,
            boolean doneAnyDaily,
            QuestCard nextStory,
            String nextStoryHint,
            List<QuestCard> activeQuests,
            List<QuestCard> todayDailies,
            boolean canTake,
            boolean canList,
            boolean canStats,
            boolean canViewCurrent) {
        static QuestsSummary unavailable() {
            return new QuestsSummary(false, false, false, false, false, false, null, "", List.of(), List.of(), false, false, false, false);
        }
    }

    record TechSummary(
            boolean slimefunEnabled,
            boolean worldEnabled,
            boolean jegPresent,
            boolean jegCompatible,
            boolean hasOpenGuidePerm,
            boolean hasSurvivalBook,
            boolean hasGuidePerm,
            boolean hasSearchPerm,
            boolean hasSfzhSearch) {
        static TechSummary unavailable() {
            return new TechSummary(false, false, false, false, false, false, false, false, false);
        }
        boolean available() { return slimefunEnabled && worldEnabled; }
        boolean hasAnySearch() { return hasSfzhSearch || hasSearchPerm; }
    }

    record IntelSummary(
            boolean xApocalypseAvailable,
            boolean bloodMoonEnabled,
            boolean bloodMoonActive,
            boolean bloodMoonForced,
            int daysUntilBloodMoon,
            boolean infected,
            long infectionRemainingSeconds,
            boolean airdropAvailable,
            boolean airdropUserPerm,
            int activeDropsCount,
            String nearestDropSummary,
            long nextSupplySeconds,
            String claimLocationLabel) {
        static IntelSummary empty() {
            return new IntelSummary(false, false, false, false, -1, false, 0, false, false, 0, "", -1, "");
        }
    }

    record ToolsSummary(
            boolean landClaimAvailable,
            boolean landClaimMenuPerm,
            boolean landClaimInfoPerm,
            boolean tpaAvailable,
            boolean tpaAcceptPerm,
            boolean tpaDenyPerm,
            boolean feedbackAvailable,
            boolean campAvailable,
            boolean campHomePerm,
            boolean campSetPerm,
            boolean p2aRewardsAvailable) {
        ToolsSummary(boolean landClaimAvailable, boolean landClaimInfoPerm, boolean tpaAvailable, boolean feedbackAvailable) {
            this(landClaimAvailable, landClaimAvailable, landClaimInfoPerm, tpaAvailable, tpaAvailable, tpaAvailable,
                    feedbackAvailable, false, false, false, true);
        }
        ToolsSummary(boolean landClaimAvailable, boolean landClaimInfoPerm, boolean tpaAvailable, boolean feedbackAvailable, boolean campAvailable) {
            this(landClaimAvailable, landClaimAvailable, landClaimInfoPerm, tpaAvailable, tpaAvailable, tpaAvailable,
                    feedbackAvailable, campAvailable, campAvailable, campAvailable, true);
        }
        ToolsSummary(boolean landClaimAvailable, boolean landClaimInfoPerm, boolean tpaAvailable, boolean tpaAcceptPerm, boolean tpaDenyPerm,
                     boolean feedbackAvailable, boolean campAvailable, boolean campHomePerm, boolean campSetPerm, boolean p2aRewardsAvailable) {
            this(landClaimAvailable, landClaimAvailable, landClaimInfoPerm, tpaAvailable, tpaAcceptPerm, tpaDenyPerm,
                    feedbackAvailable, campAvailable, campHomePerm, campSetPerm, p2aRewardsAvailable);
        }
    }

    record RegionGoalCard(
            String key,
            String title,
            String kind,
            int count,
            int readyCount,
            int target,
            int myContribution,
            boolean done,
            boolean open,
            boolean donation) {
        RegionGoalCard(
                String key,
                String title,
                String kind,
                int count,
                int target,
                int myContribution,
                boolean done,
                boolean open,
                boolean donation) {
            this(key, title, kind, count, count, target, myContribution, done, open, donation);
        }
    }

    record RegionCard(
            String id,
            String title,
            String stateCode,
            String stateLabel,
            boolean paused,
            boolean hiddenUndiscovered,
            String coordsText,
            String summary,
            double myTotalScore,
            boolean myDistinguished,
            boolean waitingNextEra,
            boolean dailySupplyFeature,
            boolean dailySupplyAvailableToday,
            boolean storyReplayAvailable,
            List<String> claimableReceipts,
            List<RegionGoalCard> stageGoals,
            List<String> topContributors,
            boolean unverifiedPending,
            String verificationLabel) {
        RegionCard(
                String id,
                String title,
                String stateCode,
                String stateLabel,
                boolean paused,
                boolean hiddenUndiscovered,
                String coordsText,
                String summary,
                double myTotalScore,
                boolean myDistinguished,
                boolean waitingNextEra,
                boolean dailySupplyFeature,
                boolean dailySupplyAvailableToday,
                boolean storyReplayAvailable,
                List<String> claimableReceipts,
                List<RegionGoalCard> stageGoals,
                List<String> topContributors) {
            this(id, title, stateCode, stateLabel, paused, hiddenUndiscovered, coordsText, summary,
                    myTotalScore, myDistinguished, waitingNextEra, dailySupplyFeature, dailySupplyAvailableToday,
                    storyReplayAvailable, claimableReceipts, stageGoals, topContributors, false, "");
        }
    }

    record RegionMenuSummary(
            boolean enabled,
            int totalClaimable,
            List<RegionCard> regions) {
        static RegionMenuSummary disabled() {
            return new RegionMenuSummary(false, 0, List.of());
        }
    }

    final CampaignSummary campaign;
    final QuestsSummary quests;
    final TechSummary tech;
    final IntelSummary intel;
    final NoticeFeed.Snapshot notices;
    final boolean expansionAvailable;
    final List<Expansion.ActivityView> activities;
    final List<Expansion.ActivityView> claimableActivities;
    final ToolsSummary tools;
    final RegionMenuSummary regions;

    HandbookSnapshot(
            CampaignSummary campaign,
            QuestsSummary quests,
            TechSummary tech,
            IntelSummary intel,
            NoticeFeed.Snapshot notices,
            boolean expansionAvailable,
            List<Expansion.ActivityView> activities,
            List<Expansion.ActivityView> claimableActivities,
            ToolsSummary tools) {
        this(campaign, quests, tech, intel, notices, expansionAvailable, activities, claimableActivities, tools, RegionMenuSummary.disabled());
    }

    HandbookSnapshot(
            CampaignSummary campaign,
            QuestsSummary quests,
            TechSummary tech,
            IntelSummary intel,
            NoticeFeed.Snapshot notices,
            boolean expansionAvailable,
            List<Expansion.ActivityView> activities,
            List<Expansion.ActivityView> claimableActivities,
            ToolsSummary tools,
            RegionMenuSummary regions) {
        this.campaign = Objects.requireNonNull(campaign);
        this.quests = Objects.requireNonNull(quests);
        this.tech = Objects.requireNonNull(tech);
        this.intel = Objects.requireNonNull(intel);
        this.notices = notices;
        this.expansionAvailable = expansionAvailable;
        this.activities = List.copyOf(activities);
        this.claimableActivities = List.copyOf(claimableActivities);
        this.tools = Objects.requireNonNull(tools);
        this.regions = regions == null ? RegionMenuSummary.disabled() : regions;
    }

    boolean isOnboarding() {
        if (campaign.era() > 0 || campaign.hasContribution()) return false;
        if (!quests.available()) return false;
        return !quests.doneVol01() || !quests.doneVol16();
    }

    int totalClaimable() {
        return campaign.claimableIds().size() + claimableActivities.size() + regions.totalClaimable();
    }

    boolean hasActivitiesSection() {
        return expansionAvailable || !claimableActivities.isEmpty() || intel.xApocalypseAvailable() || intel.airdropAvailable();
    }

    boolean hasNoticesSection() {
        return notices != null;
    }

    MenuPolicy.FeatureFlags featureFlags() {
        return new MenuPolicy.FeatureFlags(
                isOnboarding(),
                quests.available(),
                tech.available(),
                hasActivitiesSection(),
                hasNoticesSection(),
                campaign.hasAnyHonor(),
                totalClaimable(),
                regions.enabled()
        );
    }
}
