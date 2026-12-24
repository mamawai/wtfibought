-- 预测市场和游戏钱包下线，两步里的第一步：只加列、搬数，不动旧的表和列。旧版本在交接完成前还在跑，照常读写原来那些。
-- 交接那几分钟里旧版本新结的注、新划进游戏钱包的钱，这里赶不上；下一次发布的清理迁移再收一遍，连同改流水类型、删表删列

-- 每人在已下线功能上的累计净盈亏，和每日快照里对应的那一列
ALTER TABLE "user" ADD COLUMN IF NOT EXISTS legacy_profit DECIMAL(18,2) NOT NULL DEFAULT 0;
ALTER TABLE user_asset_snapshot ADD COLUMN IF NOT EXISTS legacy_profit DECIMAL(18,2) NOT NULL DEFAULT 0;
COMMENT ON COLUMN "user".legacy_profit IS '已下线功能（预测市场）上的累计净盈亏，下线时定下来的数，之后只有重置账户会清零';
COMMENT ON COLUMN user_asset_snapshot.legacy_profit IS '那一天 user.legacy_profit 的值';

DO $$
BEGIN
    -- 新建的库没有预测表和游戏钱包，没有数要搬
    IF to_regclass('public.prediction_bet') IS NULL THEN
        RETURN;
    END IF;

    -- 预测已了结注单的净盈亏：到手 − 本金 − 买入手续费
    UPDATE "user" u SET legacy_profit = p.amount
    FROM (SELECT user_id, ROUND(SUM(COALESCE(payout, 0) - cost - buy_fee), 2) AS amount
          FROM prediction_bet
          WHERE status IN ('WON', 'LOST', 'DRAW', 'SOLD', 'CANCELLED')
          GROUP BY user_id) p
    WHERE u.id = p.user_id;

    -- 快照里每天的预测收益照搬过来，收益曲线的历史不断
    UPDATE user_asset_snapshot SET legacy_profit = prediction_profit WHERE prediction_profit <> 0;

    -- 游戏钱包的钱并回余额，不收手续费，两个钱包各记一条流水。类型先用旧版本认得的"划转转入"，清理迁移里统一改名
    WITH src AS (
        SELECT id, game_balance AS amount FROM "user" WHERE game_balance <> 0 FOR UPDATE
    ), moved AS (
        UPDATE "user" u SET balance = u.balance + s.amount, game_balance = 0, updated_at = NOW()
        FROM src s
        WHERE u.id = s.id
        RETURNING u.id, s.amount, u.balance
    )
    INSERT INTO user_ledger (user_id, wallet, biz_type, delta, balance_after, remark)
    SELECT id, 'GAME', 'WALLET_TRANSFER_IN', -amount, 0, '游戏钱包下线，并回余额' FROM moved
    UNION ALL
    SELECT id, 'BALANCE', 'WALLET_TRANSFER_IN', amount, balance, '游戏钱包下线，并回余额' FROM moved;
END $$;
