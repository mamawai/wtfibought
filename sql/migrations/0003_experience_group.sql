-- 经验账本加大类：同一类问题的条目归到一个大类下，大类合起来记账、转正、退役；条目加所属大类，空＝没归类。
-- 顺带补上以前开新局带过去的条目缺的「建它的复盘」
CREATE TABLE IF NOT EXISTS ai_trader_experience_group (
    id                BIGSERIAL PRIMARY KEY,
    trader_id         BIGINT NOT NULL,
    round_no          INT NOT NULL,
    name              VARCHAR(255) NOT NULL,
    kind              VARCHAR(12) NOT NULL,
    promoted          BOOLEAN NOT NULL DEFAULT FALSE,
    direction         VARCHAR(12) NOT NULL,
    status            VARCHAR(12) NOT NULL DEFAULT 'ACTIVE',
    segment_review_id BIGINT,
    idle_reviews      INT NOT NULL DEFAULT 0,
    pinned            BOOLEAN NOT NULL DEFAULT FALSE,
    created_review_id BIGINT,
    retired_review_id BIGINT,
    retire_reason     VARCHAR(255),
    created_at        TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at        TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX IF NOT EXISTS idx_ateg_trader_round_status ON ai_trader_experience_group (trader_id, round_no, status);
COMMENT ON TABLE ai_trader_experience_group IS 'AI Trader经验账本的大类：同一类问题的条目归在一起，统一复盘建类、归入、改名、移出、删除；大类把下面现役条目名下的单子合起来算（同一笔只算一次），转正、降级、闲置退役按大类判';
COMMENT ON COLUMN ai_trader_experience_group.name IS '类名：这一类问题的共同点，复盘写，可改名';
COMMENT ON COLUMN ai_trader_experience_group.kind IS 'HYPOTHESIS假设/RULE规律（合起来的账够了由代码转正，或归进了已转正的条目）/GAP执行缺口类（只放执行缺口，不转正）';
COMMENT ON COLUMN ai_trader_experience_group.promoted IS '自己按合起来的账转正过；只因为归进了规律才算规律的是false，那几条规律都走了就退回假设';
COMMENT ON COLUMN ai_trader_experience_group.direction IS '方向，和下面的条目一致：OPPORTUNITY机会型/RESTRICTION限制型/EXECUTION执行型';
COMMENT ON COLUMN ai_trader_experience_group.status IS 'ACTIVE现役 RETIRED退役：退役时下面的条目随它一起不再生效（条目自己的状态不动），恢复时一起回来；下面的条目都走了就删掉，主人钉住的留着';
COMMENT ON COLUMN ai_trader_experience_group.segment_review_id IS '当前段从哪篇复盘之后算起（转正、降级、归进已转正的条目时另起一段）；NULL=从头算。转正降级只看当前段的单子，各条目新增时自带的单子不算';
COMMENT ON COLUMN ai_trader_experience_group.idle_reviews IS '连续几篇复盘下面的条目都没有新单子，满10篇大类退役；钉住的、已转正的限制型不加一';
COMMENT ON COLUMN ai_trader_experience_group.pinned IS '主人钉住：不自动降级、不自动退役，复盘删不掉，下面的条目都走了也留着；下面有钉住的条目也算钉住';

ALTER TABLE ai_trader_experience ADD COLUMN IF NOT EXISTS group_id BIGINT;
CREATE INDEX IF NOT EXISTS idx_ate_group ON ai_trader_experience (group_id);
COMMENT ON COLUMN ai_trader_experience.group_id IS '所属大类（ai_trader_experience_group.id），NULL=没归类；归进大类后转正、降级、闲置退役看大类；停用的条目不挂在大类下';

-- 以前开新局带过去的条目没记建它的复盘：取它名下单子里最早那篇补上，新增时自带的单子就挂在建它的那篇上
UPDATE ai_trader_experience e
SET created_review_id = t.first_review
FROM (SELECT experience_id, MIN(review_id) AS first_review FROM ai_trader_experience_trade GROUP BY experience_id) t
WHERE e.id = t.experience_id AND e.created_review_id IS NULL;
