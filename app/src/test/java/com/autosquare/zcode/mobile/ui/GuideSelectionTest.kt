package com.autosquare.zcode.mobile.ui

import com.autosquare.zcode.mobile.ui.Guide.Huawei
import com.autosquare.zcode.mobile.ui.Guide.Killed
import com.autosquare.zcode.mobile.ui.Guide.NoBanner
import com.autosquare.zcode.mobile.ui.Guide.NotificationsOff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 页面加载后选哪张引导卡片。华为各项对应 JEF-AN00 上的行为，其余对应原生 Android。 */
class GuideSelectionTest {

    private fun pick(
        killedBySystem: Boolean = false,
        huawei: Boolean = false,
        huaweiGuideShown: Boolean = false,
        canNotify: Boolean = true,
        notifyGuideShown: Boolean = false,
        bannerGuideShown: Boolean = false,
        channelLowered: Boolean = false,
    ): Guide? = pickGuide(killedBySystem, huawei, huaweiGuideShown, canNotify, notifyGuideShown, bannerGuideShown, channelLowered)

    @Test
    fun stockAndroid_withDefaultSettings_showsNoGuide() {
        assertNull(pick())
    }

    @Test
    fun stockAndroid_channelLowered_showsBannerGuideOnce() {
        assertEquals(NoBanner, pick(channelLowered = true))
        assertNull(pick(channelLowered = true, bannerGuideShown = true))
    }

    @Test
    fun huaweiFirstUse_showsHuaweiGuideBeforeAnythingElse() {
        assertEquals(Huawei, pick(huawei = true, channelLowered = true))
        assertEquals(Huawei, pick(huawei = true, killedBySystem = false, canNotify = false))
    }

    @Test
    fun huaweiAfterFirstUse_showsBannerGuideOnce_regardlessOfChannel() {
        // 华为的横幅开关读不到，通道读数是 HIGH 时也要引导。
        assertEquals(NoBanner, pick(huawei = true, huaweiGuideShown = true))
        assertNull(pick(huawei = true, huaweiGuideShown = true, bannerGuideShown = true))
    }

    @Test
    fun notificationsOff_showsNotifyGuideOnce_andNeverBannerGuide() {
        assertEquals(NotificationsOff, pick(canNotify = false))
        assertEquals(NotificationsOff, pick(canNotify = false, channelLowered = true, bannerGuideShown = true))
        assertNull(pick(canNotify = false, notifyGuideShown = true))
        assertNull(pick(canNotify = false, notifyGuideShown = true, huawei = true, huaweiGuideShown = true))
    }

    @Test
    fun systemKill_outranksOtherGuides() {
        assertEquals(Killed, pick(killedBySystem = true, huawei = true, canNotify = false, channelLowered = true))
    }
}
