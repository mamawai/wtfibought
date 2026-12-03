package com.mawai.wiibagent.agy;

import com.mawai.wiibcommon.aspect.RequireAdminAspect;

/**
 * agy 只给站点主人一个人的 trader 用：谷歌的条款不许一份额度几个用户共用。
 * 主人就是管理员（1 号用户），服务器上那份 agy 登录也是他本人登的。
 */
public final class AgyOwner {

    private AgyOwner() {
    }

    public static boolean is(long userId) {
        return userId == RequireAdminAspect.ADMIN_USER_ID;
    }
}
