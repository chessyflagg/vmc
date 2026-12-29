package io.wasteland.progression.season.slimefun;

/**
 * Fail-closed failure codes for Slimefun typed reward eligibility.
 *
 * <p>This type carries no authority, token, grant or ledger reference. It is only a
 * diagnostic returned by the pure eligibility resolver and the read-only adapter.</p>
 */
public enum SlimefunRewardFailure {
    INVALID_ID,
    INVALID_QUANTITY,
    INVALID_REWARD_LINE,
    GROUP_EMPTY,
    GROUP_TOO_LARGE,
    CATALOG_MISSING,
    UNKNOWN_ID,
    ERA_TOO_LOW,
    APPROVAL_MISSING,
    APPROVAL_STALE,
    SAFETY_NOT_APPROVED,
    VERSION_MISMATCH,
    NOT_MAIN_THREAD,
    PLAYER_OFFLINE,
    SLIMEFUN_UNAVAILABLE,
    WORLD_DISABLED,
    ITEM_NOT_REGISTERED,
    ITEM_DISABLED,
    ITEM_IDENTITY_MISMATCH,
    RESEARCH_MAPPING_NOT_VERIFIED,
    RESEARCH_MAPPING_MISMATCH,
    NO_RESEARCH_DEFAULT_DENY,
    PROFILE_NOT_LOADED,
    RESEARCH_UNKNOWN,
    NOT_RESEARCHED,
    UNSUPPORTED_TYPED_KIND,
    DUPLICATE_SLIMEFUN_ID,
    CLONE_IDENTITY_MISMATCH,
    CLONE_AMOUNT_MISMATCH;

    /**
     * Transient/unknown states are display as "待核对" in previews. They are still NEVER
     * selectable; this only prevents a preview from falsely presenting them as permanent loss.
     */
    public boolean isPendingRecheck() {
        return switch (this) {
            case NOT_MAIN_THREAD, PLAYER_OFFLINE, PROFILE_NOT_LOADED, RESEARCH_UNKNOWN -> true;
            default -> false;
        };
    }

    public String displayZh() {
        return switch (this) {
            case INVALID_ID -> "无效的物品ID";
            case INVALID_QUANTITY -> "无效的数量";
            case INVALID_REWARD_LINE -> "无效的奖励条目";
            case GROUP_EMPTY -> "空奖励组";
            case GROUP_TOO_LARGE -> "奖励组条目过多";
            case CATALOG_MISSING -> "缺少冻结候选白名单";
            case UNKNOWN_ID -> "不在冻结候选白名单";
            case ERA_TOO_LOW -> "结算时代未达到候选最低时代";
            case APPROVAL_MISSING -> "缺少Root安全批准";
            case APPROVAL_STALE -> "安全批准与冻结候选白名单不匹配";
            case SAFETY_NOT_APPROVED -> "该项未获Root安全批准";
            case VERSION_MISMATCH -> "Slimefun版本与已验证版本不匹配";
            case NOT_MAIN_THREAD -> "待核对：非Bukkit主线程";
            case PLAYER_OFFLINE -> "待核对：玩家不在线";
            case SLIMEFUN_UNAVAILABLE -> "Slimefun未启用或不可用";
            case WORLD_DISABLED -> "当前世界禁用该物品或Slimefun";
            case ITEM_NOT_REGISTERED -> "Slimefun物品未注册";
            case ITEM_DISABLED -> "Slimefun物品已禁用";
            case ITEM_IDENTITY_MISMATCH -> "返回物品不是准确的Slimefun身份";
            case RESEARCH_MAPPING_NOT_VERIFIED -> "研究映射未核实";
            case RESEARCH_MAPPING_MISMATCH -> "实际研究与批准映射不一致";
            case NO_RESEARCH_DEFAULT_DENY -> "无研究项默认拒绝且缺少独立Root批准";
            case PROFILE_NOT_LOADED -> "待核对：玩家Profile未加载";
            case RESEARCH_UNKNOWN -> "待核对：研究状态未知";
            case NOT_RESEARCHED -> "玩家个人尚未研究该项";
            case UNSUPPORTED_TYPED_KIND -> "混合组含非Slimefun类型，本轮不处理";
            case DUPLICATE_SLIMEFUN_ID -> "同一奖励组重复出现Slimefun ID";
            case CLONE_IDENTITY_MISMATCH -> "克隆前后Slimefun身份不一致";
            case CLONE_AMOUNT_MISMATCH -> "克隆前后数量不一致";
        };
    }
}
