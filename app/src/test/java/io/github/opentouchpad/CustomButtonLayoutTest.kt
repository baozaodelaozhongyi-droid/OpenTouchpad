package io.github.opentouchpad

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CustomButtonLayoutTest {

    // ── 加权弹性线段分配 / 挤占 / 步进边界 ──

    @Test
    fun weightedSegmentsFillExactSpanPreserveGapAndMinCircle() {
        val span = 420
        val gap = 12
        val minItem = 60
        val weights = listOf(1.8f, 1.1f, 0.7f)
        val segs = computeWeightedEdgeSegments(span, weights, gap, minItem)
        assertEquals(3, segs.size)

        // 首从 0 开始，相邻间距严格等于 gap，尾严丝合缝贴齐 span
        assertEquals(0, segs[0].first)
        for (i in 0 until segs.size - 1) {
            assertEquals(segs[i].first + segs[i].second + gap, segs[i + 1].first)
        }
        assertEquals(span, segs.last().first + segs.last().second)

        // 极端悬殊权重也不得低于 minItem
        val extreme = computeWeightedEdgeSegments(span, listOf(6.0f, 0.25f, 0.25f), gap, minItem)
        assertTrue(extreme.all { it.second >= minItem })
        assertEquals(span, extreme.last().first + extreme.last().second)
    }

    @Test
    fun weightedSegmentsDegradeSmoothlyWhenSpanTooTight() {
        val span = 120
        val gap = 12
        val minItem = 60 // 3 * 60 + 2 * 12 = 204 > 120 -> 降级为均匀安全值
        val segs = computeWeightedEdgeSegments(span, listOf(3.0f, 1.0f, 0.5f), gap, minItem)
        assertEquals(3, segs.size)
        assertEquals(0, segs[0].first)
        assertEquals(span, segs.last().first + segs.last().second)
        for (i in 0 until segs.size - 1) {
            assertEquals(segs[i].first + segs[i].second + gap, segs[i + 1].first)
        }
        // 降级下均匀分布，差值不超过 1px
        val maxW = segs.maxOf { it.second }
        val minW = segs.minOf { it.second }
        assertTrue(maxW - minW <= 1)
    }

    @Test
    fun dragEdgeDividerBorrowsCascadeAndStopsAtMinimum() {
        val span = 300
        val gap = 10
        val minItem = 60
        val initial = listOf(1.0f, 1.0f, 1.0f)

        // 向右大幅拖动第一个分隔点，紧邻第 2 颗触底后顺延挤小第 3 颗，第 2/3 颗都停在 60px
        val pushedRight = dragEdgeDivider(initial, dividerIndex = 0, deltaPx = 500f, totalSpan = span, gap = gap, minItemSize = minItem)
        val segsRight = computeWeightedEdgeSegments(span, pushedRight, gap, minItem)
        assertTrue(segsRight[0].second > 140)
        assertTrue(segsRight[1].second >= minItem)
        assertTrue(segsRight[2].second >= minItem)
        assertEquals(span, segsRight.last().first + segsRight.last().second)

        // 向左反向拖动第 2 个分隔点，左侧兄弟等量让位
        val pushedLeft = dragEdgeDivider(initial, dividerIndex = 1, deltaPx = -500f, totalSpan = span, gap = gap, minItemSize = minItem)
        val segsLeft = computeWeightedEdgeSegments(span, pushedLeft, gap, minItem)
        assertTrue(segsLeft[2].second > 140)
        assertTrue(segsLeft[0].second >= minItem)
        assertTrue(segsLeft[1].second >= minItem)
    }

    @Test
    fun nudgeEdgeItemWeightConservesTotalWeightAndStopsOnSingleEdge() {
        val weights = listOf(1.0f, 1.0f, 1.0f)
        val widened = nudgeEdgeItemWeight(weights, itemIndex = 0, stepDelta = CUSTOM_WEIGHT_NUDGE_STEP, totalSpan = 320, gap = 10, minItemSize = 56)
        assertTrue(widened[0] > weights[0])
        assertTrue(widened[1] < weights[1])
        assertEquals(weights.sum(), widened.sum(), 0.05f)

        val narrowed = nudgeEdgeItemWeight(widened, itemIndex = 0, stepDelta = -CUSTOM_WEIGHT_NUDGE_STEP, totalSpan = 320, gap = 10, minItemSize = 56)
        assertTrue(narrowed[0] < widened[0])
        assertEquals(weights.sum(), narrowed.sum(), 0.05f)

        // 1 键边不变
        val single = listOf(1.5f)
        assertEquals(single, nudgeEdgeItemWeight(single, 0, 0.5f, 320, 10, 56))
        assertEquals(listOf(1.0f, 1.0f, 1.0f), equalizeEdgeWeights(3))
    }

    // ── 四角归属 / 空边回收 / 几何 ──

    @Test
    fun customGeometryRespectsAllCornerModesAndEmptyEdgeReclaim() {
        val width = 600
        val density = 3f
        val gap = 18

        // 1. HORIZONTAL_FULL: 顶底贯通左右齐平网格外缘
        val hCfg = CUSTOM_TEMPLATE_BALANCED.config
        val hLayout = computeCustomControlLayout(width, customControlGridHeight(width, density, gap, hCfg), density, gap, hCfg)
        assertEquals(10, hLayout.slots.size)
        val top0 = hLayout.slots[0]
        val topLast = hLayout.slots[2]
        val bottom0 = hLayout.slots[3]
        val bottomLast = hLayout.slots[5]
        val left0 = hLayout.slots[6]
        val right0 = hLayout.slots[8]
        assertEquals(left0.x, top0.x)
        assertEquals(right0.x + right0.w, topLast.x + topLast.w)
        assertEquals(left0.x, bottom0.x)
        assertEquals(right0.x + right0.w, bottomLast.x + bottomLast.w)

        // 2. VERTICAL_FULL: 左右贯通与顶边/底边上下对齐
        val vCfg = hCfg.withCorners(CornerOwnership.VERTICAL_FULL)
        val vLayout = computeCustomControlLayout(width, customControlGridHeight(width, density, gap, vCfg), density, gap, vCfg)
        val vTop0 = vLayout.slots[0]
        val vBotLast = vLayout.slots[5]
        val vLeft0 = vLayout.slots[6]
        val vLeftLast = vLayout.slots[7]
        val vRight0 = vLayout.slots[8]
        assertEquals(vTop0.y, vLeft0.y)
        assertEquals(vBotLast.y + vBotLast.h, vLeftLast.y + vLeftLast.h)
        assertEquals(vTop0.y, vRight0.y)

        // 3. OPEN_CORNERS: 顶底夹在触控板宽度之间，左右夹在触控板高度之间
        val oCfg = hCfg.withCorners(CornerOwnership.OPEN_CORNERS)
        val oLayout = computeCustomControlLayout(width, customControlGridHeight(width, density, gap, oCfg), density, gap, oCfg)
        assertEquals(oLayout.pad.x, oLayout.slots[0].x)
        assertEquals(oLayout.pad.x + oLayout.pad.w, oLayout.slots[2].x + oLayout.slots[2].w)
        assertEquals(oLayout.pad.y, oLayout.slots[6].y)
        assertEquals(oLayout.pad.y + oLayout.pad.h, oLayout.slots[7].y + oLayout.slots[7].h)

        // 4. 空边自动回收：极简底栏（上/左/右全为 0）触控板直接延伸贴齐左、右、顶三边
        val barCfg = CUSTOM_TEMPLATE_BOTTOM_BAR.config
        val barH = customControlGridHeight(width, density, gap, barCfg)
        val barLayout = computeCustomControlLayout(width, barH, density, gap, barCfg)
        assertEquals(3, barLayout.slots.size)
        assertEquals(barLayout.slots[0].x, barLayout.pad.x)
        assertEquals(barLayout.slots[2].x + barLayout.slots[2].w, barLayout.pad.x + barLayout.pad.w)
        assertTrue("Empty top/sides layout must be shorter than balanced 4-side layout",
            barH < customControlGridHeight(width, density, gap, hCfg))

        // 5. 右手 L 型：顶=0 右=0，触控板紧贴右上外缘
        val lCfg = CUSTOM_TEMPLATE_RIGHT_L.config
        val lLayout = computeCustomControlLayout(width, customControlGridHeight(width, density, gap, lCfg), density, gap, lCfg)
        assertEquals(6, lLayout.slots.size)
        // 右侧无按钮，触控板右边直抵底边最右颗右端
        assertEquals(lLayout.slots[2].x + lLayout.slots[2].w, lLayout.pad.x + lLayout.pad.w)
        // 顶部无按钮，左侧首颗上沿对齐触控板上沿
        assertEquals(lLayout.pad.y, lLayout.slots[3].y)
    }

    // ── 编解码 / 模板 / 左右镜像 ──

    @Test
    fun configEncodeDecodeRoundTripAndSanitizesBadInput() {
        for (tpl in CUSTOM_TEMPLATES) {
            val encoded = tpl.config.encode()
            val decoded = CustomLayoutConfig.decode(encoded)
            assertEquals(tpl.config, decoded)
            assertEquals(tpl, templateMatching(decoded!!))
        }
        assertNull(CustomLayoutConfig.decode(null))
        assertNull(CustomLayoutConfig.decode(""))
        assertNull(CustomLayoutConfig.decode("hfull|0,0,0,0|;;;"))
        assertNull(CustomLayoutConfig.decode("bad"))

        val clamped = CustomLayoutConfig(99, -2, 2, 1, topWeights = listOf(100f, Float.NaN, 0.01f)).normalized()
        assertEquals(CUSTOM_EDGE_MAX_COUNT, clamped.topCount)
        assertEquals(0, clamped.bottomCount)
        assertEquals(CUSTOM_EDGE_MAX_COUNT, clamped.topWeights.size)
        assertEquals(CUSTOM_WEIGHT_MAX, clamped.topWeights[0])
        assertEquals(CUSTOM_WEIGHT_DEFAULT, clamped.topWeights[1])
        assertEquals(CUSTOM_WEIGHT_MIN, clamped.topWeights[2])
    }

    @Test
    fun templatesAreValidForSingleAndMultiPage() {
        for (tpl in CUSTOM_TEMPLATES) {
            val n = tpl.config.totalSlots
            assertEquals(n, tpl.singlePage.size)
            assertTrue("${tpl.id} singlePage must have MOVE_PANEL", PadAction.MOVE_PANEL in tpl.singlePage)
            assertTrue(isButtonPageGuardSatisfied(listOf(tpl.singlePage), positionLocked = false))

            val p2 = templatePages(tpl, 2).take(2)
            assertEquals(n, p2[0].size)
            assertEquals(n, p2[1].size)
            assertTrue("${tpl.id} multi page0 must have NEXT_PAGE", PadAction.NEXT_PAGE in p2[0])
            assertTrue("${tpl.id} multi must pass guard", isButtonPageGuardSatisfied(p2, positionLocked = false))
        }
    }

    @Test
    fun mirrorCustomLayoutHorizontallyIsInvolutive() {
        val cfg = CustomLayoutConfig(
            topCount = 3,
            bottomCount = 2,
            leftCount = 3,
            rightCount = 1,
            corners = CornerOwnership.HORIZONTAL_FULL,
            topWeights = listOf(2.0f, 1.2f, 0.8f),
            bottomWeights = listOf(1.6f, 0.9f),
            leftWeights = listOf(1.5f, 1.0f, 0.7f),
            rightWeights = listOf(1.1f),
        )
        val p0 = listOf(
            // top (3)
            PadAction.CLICK, PadAction.BACK, PadAction.HOME,
            // bottom (2)
            PadAction.DRAG_LOCK, PadAction.NEXT_PAGE,
            // left (3)
            PadAction.SCROLL_UP, PadAction.SCROLL_DOWN, PadAction.MOVE_PANEL,
            // right (1)
            PadAction.RESIZE_PANEL,
        )
        val (mCfg, mPages) = mirrorCustomLayoutHorizontally(cfg, listOf(p0))
        assertEquals(3, mCfg.topCount)
        assertEquals(2, mCfg.bottomCount)
        assertEquals(1, mCfg.leftCount)
        assertEquals(3, mCfg.rightCount)
        assertEquals(listOf(0.8f, 1.2f, 2.0f), mCfg.topWeights)
        assertEquals(listOf(0.9f, 1.6f), mCfg.bottomWeights)
        assertEquals(listOf(1.1f), mCfg.leftWeights)
        assertEquals(listOf(1.5f, 1.0f, 0.7f), mCfg.rightWeights)
        assertEquals(
            listOf(
                PadAction.HOME, PadAction.BACK, PadAction.CLICK,
                PadAction.NEXT_PAGE, PadAction.DRAG_LOCK,
                PadAction.RESIZE_PANEL,
                PadAction.SCROLL_UP, PadAction.SCROLL_DOWN, PadAction.MOVE_PANEL,
            ),
            mPages[0],
        )

        // 执行两次严格还原
        val (backCfg, backPages) = mirrorCustomLayoutHorizontally(mCfg, mPages)
        assertEquals(cfg.normalized(), backCfg)
        assertEquals(listOf(p0), backPages)
    }

    @Test
    fun remapPagesPreservesActionsPerEdgeOnCountChange() {
        val oldCfg = CustomLayoutConfig(topCount = 2, bottomCount = 2, leftCount = 1, rightCount = 1)
        val oldPage = listOf(
            PadAction.CLICK, PadAction.BACK,
            PadAction.HOME, PadAction.RECENTS,
            PadAction.MOVE_PANEL,
            PadAction.RESIZE_PANEL,
        )
        val newCfg = oldCfg.withCount(CustomEdge.TOP, 3)
        val remapped = remapPagesForConfigChange(oldCfg, newCfg, listOf(oldPage))
        assertEquals(7, remapped[0].size)
        assertEquals(PadAction.CLICK, remapped[0][0])
        assertEquals(PadAction.BACK, remapped[0][1])
        assertEquals(PadAction.NONE, remapped[0][2])
        assertEquals(PadAction.HOME, remapped[0][3])
        assertEquals(PadAction.RECENTS, remapped[0][4])
        assertEquals(PadAction.MOVE_PANEL, remapped[0][5])
        assertEquals(PadAction.RESIZE_PANEL, remapped[0][6])
    }

    // ── 多页翻页系统 / 安全守卫 / 自动回首页 / 位置锁定 ──

    @Test
    fun pageRingNavigationAndCoercion() {
        assertEquals(1, coerceButtonPageCount(0))
        assertEquals(4, coerceButtonPageCount(9))
        assertEquals(0, nextButtonPage(0, 1))
        assertEquals(1, nextButtonPage(0, 2))
        assertEquals(0, nextButtonPage(1, 2))
        assertEquals(2, nextButtonPage(1, 4))
        assertEquals(0, nextButtonPage(3, 4))
    }

    @Test
    fun multiPageMoveKeyReachabilityAndPositionLockGuard() {
        val page0NoMoveWithNext = listOf(PadAction.CLICK, PadAction.BACK, PadAction.HOME, PadAction.NEXT_PAGE)
        val page0NoMoveNoNext = listOf(PadAction.CLICK, PadAction.BACK, PadAction.HOME, PadAction.RECENTS)
        val page1WithMove = listOf(PadAction.MOVE_PANEL, PadAction.RESIZE_PANEL, PadAction.SETTINGS, PadAction.NEXT_PAGE)
        val page2NoMove = listOf(PadAction.VOLUME_UP, PadAction.VOLUME_DOWN, PadAction.SCREENSHOT, PadAction.NEXT_PAGE)

        // 合法：第 1 页无移动键但有 NEXT_PAGE，第 2 页含 MOVE_PANEL
        assertTrue(isButtonPageGuardSatisfied(listOf(page0NoMoveWithNext, page1WithMove), positionLocked = false))
        // 非法：第 1 页缺少 NEXT_PAGE，导致第 2 页的移动键不可达
        assertFalse(isButtonPageGuardSatisfied(listOf(page0NoMoveNoNext, page1WithMove), positionLocked = false))
        // 合法：锁定位之后哪怕全页无 MOVE_PANEL 也允许
        assertTrue(isButtonPageGuardSatisfied(listOf(page0NoMoveNoNext, page2NoMove), positionLocked = true))

        // 禁止删掉第 1 页唯一通往含移动键副页的 NEXT_PAGE
        assertNull(replacePageSlot(listOf(page0NoMoveWithNext, page1WithMove), page = 0, slot = 3, picked = PadAction.BACK, positionLocked = false))
        // 禁止删掉全页最后一个 MOVE_PANEL
        assertNull(replacePageSlot(listOf(page0NoMoveWithNext, page1WithMove), page = 1, slot = 0, picked = PadAction.BACK, positionLocked = false))
        // 位置锁定下允许自由删掉
        assertNotNull(replacePageSlot(listOf(page0NoMoveWithNext, page1WithMove), page = 1, slot = 0, picked = PadAction.BACK, positionLocked = true))

        // 修复不可达多页配置
        val repaired = repairButtonPages(listOf(page0NoMoveNoNext, page1WithMove), positionLocked = false)
        assertTrue(isButtonPageGuardSatisfied(repaired, positionLocked = false))
        assertTrue(PadAction.NEXT_PAGE in repaired[0])
    }

    @Test
    fun ensureFirstPageHasNextKeyInjectsNextKeyWhenEnablingMultiPage() {
        // 8 键默认首页含 MOVE_PANEL 但无 NEXT_PAGE：1→2 页时应自动补一颗 NEXT_PAGE 且保留 MOVE_PANEL
        val p0 = DEFAULT_BUTTONS_8
        val p1 = secondaryPageDefaults(8)
        val updated = ensureFirstPageHasNextKey(listOf(p0, p1), positionLocked = false)
        assertTrue(PadAction.NEXT_PAGE in updated[0])
        assertTrue(PadAction.MOVE_PANEL in updated[0])
        assertTrue(isButtonPageGuardSatisfied(updated, positionLocked = false))

        // 已有 NEXT_PAGE 时原样保留
        assertEquals(updated, ensureFirstPageHasNextKey(updated, positionLocked = false))

        // 仅 1 个槽位且未锁定位：不能覆盖唯一的 MOVE_PANEL
        val singleUnlocked = listOf(listOf(PadAction.MOVE_PANEL), listOf(PadAction.NEXT_PAGE))
        assertEquals(singleUnlocked, ensureFirstPageHasNextKey(singleUnlocked, positionLocked = false))

        // 仅 1 个槽位但已锁定位：允许替换为 NEXT_PAGE
        val singleLocked = ensureFirstPageHasNextKey(singleUnlocked, positionLocked = true)
        assertEquals(listOf(PadAction.NEXT_PAGE), singleLocked[0])
    }

    @Test
    fun canFinishDragLockChecksOnlyReachablePages() {
        val p0NoNext = listOf(PadAction.CLICK, PadAction.MOVE_PANEL, PadAction.BACK, PadAction.HOME)
        val p0WithNext = listOf(PadAction.CLICK, PadAction.MOVE_PANEL, PadAction.BACK, PadAction.NEXT_PAGE)
        val p1WithDrag = listOf(PadAction.DRAG_LOCK, PadAction.VOLUME_UP, PadAction.VOLUME_DOWN, PadAction.NEXT_PAGE)

        assertFalse(canFinishDragLock(listOf(p0NoNext, p1WithDrag), padDragLockGestureEnabled = false))
        assertTrue(canFinishDragLock(listOf(p0NoNext, p1WithDrag), padDragLockGestureEnabled = true))
        assertTrue(canFinishDragLock(listOf(p0WithNext, p1WithDrag), padDragLockGestureEnabled = false))
    }

    @Test
    fun autoReturnPolicyDistinguishesOneShotContinuousAndInterrupts() {
        // 单页或已在首页 -> NONE
        assertEquals(PageReturnPolicy.NONE, resolvePageAutoReturn(PadAction.BACK, 1, 0, true, false, false))
        assertEquals(PageReturnPolicy.NONE, resolvePageAutoReturn(PadAction.BACK, 2, 0, true, true, false))

        // 一次性动作 -> 立即回首页
        assertEquals(PageReturnPolicy.IMMEDIATE, resolvePageAutoReturn(PadAction.BACK, 2, 1, true, true, false))
        assertEquals(PageReturnPolicy.IMMEDIATE, resolvePageAutoReturn(PadAction.SCREENSHOT, 3, 2, true, true, false))

        // 连续调节 / 连按类 -> 1500ms 防抖回首页
        for (act in listOf(PadAction.VOLUME_UP, PadAction.VOLUME_DOWN, PadAction.SCROLL_UP, PadAction.PAGE_DOWN, PadAction.SWIPE_LEFT)) {
            assertEquals("Expected DEBOUNCED for $act", PageReturnPolicy.DEBOUNCED,
                resolvePageAutoReturn(act, 2, 1, true, true, false))
        }

        // NEXT_PAGE、面板把手、激活中的拖拽锁定不打断切页
        assertEquals(PageReturnPolicy.NONE, resolvePageAutoReturn(PadAction.NEXT_PAGE, 2, 1, true, true, false))
        assertEquals(PageReturnPolicy.NONE, resolvePageAutoReturn(PadAction.MOVE_PANEL, 2, 1, true, true, false))
        assertEquals(PageReturnPolicy.NONE, resolvePageAutoReturn(PadAction.RESIZE_PANEL, 2, 1, true, true, false))
        assertEquals(PageReturnPolicy.NONE, resolvePageAutoReturn(PadAction.DRAG_LOCK, 2, 1, true, true, dragLockActive = true))

        // 关闭自动回首页且本页有翻页键 -> 保持
        assertEquals(PageReturnPolicy.NONE, resolvePageAutoReturn(PadAction.BACK, 2, 1, false, pageHasNextKey = true, false))
        // 关闭自动回首页但本页无翻页键（防困住）-> 强制自动回首页
        assertEquals(PageReturnPolicy.IMMEDIATE, resolvePageAutoReturn(PadAction.BACK, 2, 1, false, pageHasNextKey = false, false))
        assertEquals(PageReturnPolicy.DEBOUNCED, resolvePageAutoReturn(PadAction.VOLUME_UP, 2, 1, false, pageHasNextKey = false, false))
    }
}
