package dev.jev.wechatmood.reply

/** The two pinned asset groups are selected independently for every relationship. */
object ReplyKnowledgeCatalog {
    private const val REFERENCES = "goutoujunshi/references"

    private val practical = listOf(
        "00-导读与使用分级.md",
        "ChatLab聊天记录分析适配.md",
        "万能吵架技巧：理性冲突处理指南.md",
        "万能夸人的话术技巧：真诚认可的实用指南.md",
        "为他人提供情绪价值：温暖且有效的回应指南.md",
        "主动表达、第一次见面与自然接触.md",
        "公开表达案例的伦理转译.md",
        "关系投入失衡：互惠判断、降级投入与退出决策.md",
        "化解尴尬：轻松救场的实用指南.md",
        "场景感、松弛感与社交校准：从接话到关系推进.md",
        "实战话术编排器：从一句回复到后续分支.md",
        "巧妙接话技巧：让沟通更流畅的实用指南.md",
        "废话文学回复指南：轻松应对各类场景.md",
        "托人办事的高效话术指南.md",
        "提升表达逻辑性：从混乱到清晰的实用指南.md",
        "提高气场：从内到外的力量感塑造指南.md",
        "有效拓展人脉：从建立到维护的实用指南.md",
        "聊天化被动为主动：引导互动的实用指南.md",
        "自然流、内在状态与结构化互动：伦理能力转译.md",
        "获得领导青睐：从价值匹配到信任建立的实用指南.md",
        "被孤立如何破局：从自我调适到建立连接的实用指南.md",
        "长期记忆与关系档案.md",
        "高情商拒绝他人：体面护边界的实用指南.md",
    ).map { "$REFERENCES/practical/$it" }

    private val knowledge = listOf(
        "01-证据分级与内容边界.md",
        "02-亲密关系心理学总论.md",
        "03-依恋理论与情绪调节.md",
        "04-MBTI人格与匹配.md",
        "05-PUA操控与伦理替代.md",
        "06-吸引约会与关系启动.md",
        "07-沟通冲突与修复.md",
        "08-同意边界性与亲密.md",
        "09-在线约会与数字关系.md",
        "10-恋爱哲学.md",
        "11-婚姻家庭与生命周期.md",
        "12-金钱家务育儿与双方家庭.md",
        "13-现代婚姻变迁史.md",
        "14-社会发展与家庭变迁.md",
        "15-分手背叛与关系修复.md",
        "16-多元关系与反刻板印象.md",
        "17-中国法律安全与危机转介.md",
        "18-实用练习与对话卡.md",
        "19-核心书单与论文索引.md",
        "20-经典社交体系的机制、证据与风险边界.md",
    ).map { "$REFERENCES/knowledge/$it" }

    val goutou = listOf("goutoujunshi/SKILL.md") + practical + knowledge

    val guanxi = listOf(
        "21-成人约会同意与边界.md",
        "22-反操控过滤器.md",
        "23-吸引与自我建设.md",
        "24-聊天回复攻略.md",
        "25-约会与相亲.md",
        "26-画像采集.md",
        "27-长期关系.md",
        "28-阶段与信号.md",
    ).map { "$REFERENCES/knowledge/$it" }
}
