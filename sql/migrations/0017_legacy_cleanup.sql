-- old-code-safe: 上一版起代码不再读写预测表、game_balance、prediction_profit，也认得 LEGACY_INCOME / LEGACY_LOSS
-- 预测市场和游戏钱包下线的第二步：收掉交接那几分钟里旧版本留下的尾巴，老流水改名，删表删列。
-- 认人只看账本，不比时间（应用和数据库的时钟不在一个时区）：重置过账户的人账本清空过，下面几步都碰不到他们

DO $$
BEGIN
    -- 新建的库没有这些表和列
    IF to_regclass('public.prediction_bet') IS NULL THEN
        RETURN;
    END IF;

    -- 旧版本在 0016 之后写的快照行只填了 prediction_profit，补到 legacy_profit
    UPDATE user_asset_snapshot SET legacy_profit = prediction_profit
    WHERE legacy_profit = 0 AND prediction_profit <> 0;

    -- 0016 之后旧版本又结进、划进游戏钱包的钱，并回余额。破产中的不并，和原来破产清空游戏钱包一样
    WITH src AS (
        SELECT u.id, u.game_balance AS amount
        FROM "user" u
        WHERE u.game_balance <> 0 AND u.is_bankrupt = FALSE
          AND EXISTS (SELECT 1 FROM user_ledger l WHERE l.user_id = u.id AND l.wallet = 'GAME')
        FOR UPDATE OF u
    ), moved AS (
        UPDATE "user" u SET balance = u.balance + s.amount, updated_at = NOW()
        FROM src s
        WHERE u.id = s.id
        RETURNING u.id, s.amount, u.balance
    )
    INSERT INTO user_ledger (user_id, wallet, biz_type, delta, balance_after, remark)
    SELECT id, 'BALANCE', 'LEGACY_INCOME', amount, balance, '游戏钱包下线，并回余额' FROM moved;

    -- 切换时还没结算的注单：本金和买入手续费全额退回余额。破产中的不退，和原来破产取消注单一样
    WITH orphan AS (
        SELECT b.user_id, ROUND(SUM(b.cost + b.buy_fee), 2) AS amount
        FROM prediction_bet b
        WHERE b.status = 'ACTIVE'
          AND EXISTS (SELECT 1 FROM user_ledger l WHERE l.user_id = b.user_id AND l.biz_type = 'PREDICTION_BUY')
        GROUP BY b.user_id
    ), paid AS (
        UPDATE "user" u SET balance = u.balance + o.amount, updated_at = NOW()
        FROM orphan o
        WHERE u.id = o.user_id AND u.is_bankrupt = FALSE
        RETURNING u.id, o.amount, u.balance
    )
    INSERT INTO user_ledger (user_id, wallet, biz_type, delta, balance_after, remark)
    SELECT id, 'BALANCE', 'LEGACY_INCOME', amount, balance, '预测市场下线，退回未结算的下注' FROM paid;

    -- 净盈亏按最终的注单重算：0016 之后旧版本又结了几笔
    UPDATE "user" u SET legacy_profit = p.amount
    FROM (SELECT user_id, ROUND(SUM(COALESCE(payout, 0) - cost - buy_fee), 2) AS amount
          FROM prediction_bet
          WHERE status IN ('WON', 'LOST', 'DRAW', 'SOLD', 'CANCELLED')
          GROUP BY user_id) p
    WHERE u.id = p.user_id
      AND EXISTS (SELECT 1 FROM user_ledger l
                  WHERE l.user_id = u.id
                    AND l.biz_type IN ('PREDICTION_BUY', 'PREDICTION_SELL', 'PREDICTION_SETTLE', 'PREDICTION_REFUND'));
END $$;

-- 游戏钱包那一侧的流水随钱包一起删；余额这一侧的老功能流水按钱的方向改成两类
DELETE FROM user_ledger WHERE wallet = 'GAME';
UPDATE user_ledger
SET biz_type = CASE WHEN delta < 0 THEN 'LEGACY_LOSS' ELSE 'LEGACY_INCOME' END
WHERE biz_type IN ('MINES_BET', 'MINES_CASHOUT', 'POKER_BET', 'POKER_PAYOUT',
                   'PREDICTION_BUY', 'PREDICTION_SELL', 'PREDICTION_SETTLE', 'PREDICTION_REFUND',
                   'BLACKJACK_CONVERT', 'WALLET_TRANSFER_OUT', 'WALLET_TRANSFER_IN');

DROP TABLE IF EXISTS prediction_bet;
DROP TABLE IF EXISTS prediction_round;
ALTER TABLE "user" DROP COLUMN IF EXISTS game_balance;
ALTER TABLE user_asset_snapshot DROP COLUMN IF EXISTS prediction_profit;

COMMENT ON COLUMN user_ledger.wallet IS '钱包：BALANCE/FROZEN/LOAN_PRINCIPAL/LOAN_INTEREST/POSITION_MARGIN';
COMMENT ON COLUMN user_ledger.fee IS 'delta 中含的手续费；仅费与本金同条 SQL 时用（现货买卖）。纯注释字段，不参与求和校验';
