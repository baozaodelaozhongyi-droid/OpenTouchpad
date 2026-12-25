package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot

// ───────────────────────── 贝叶斯运动学目标意图预测 + 运动空间命中区扩大（零 android.* / 热路径零分配） ─────────────────────────

internal const val TARGET_SNAPSHOT_MAX_COUNT = 384
internal const val TARGET_SNAP_MAX_WIDTH_DP = 280f
internal const val TARGET_SNAP_MAX_HEIGHT_DP = 180f
internal const val TARGET_SNAP_SLIM_MAX_SHORT_DP = 88f
internal const val TARGET_SNAP_SLIM_MAX_LONG_DP = 560f
internal const val TARGET_SNAP_MAX_SCREEN_AREA_FRACTION = 0.30f

/** 判断低层级窗口中的控件中心是否被更高层级的交互窗口遮挡。 */
internal fun isRectOccludedByWindowBounds(
    left: Float,
    top: Float,
    right: Float,
    bottom: Float,
    higherWindowRects: FloatArray,
    higherWindowCount: Int,
): Boolean {
    if (higherWindowCount <= 0) return false
    val cx = (left + right) * 0.5f
    val cy = (top + bottom) * 0.5f
    for (i in 0 until higherWindowCount) {
        val base = i * 4
        if (cx >= higherWindowRects[base] && cx <= higherWindowRects[base + 2] &&
            cy >= higherWindowRects[base + 1] && cy <= higherWindowRects[base + 3]
        ) {
            return true
        }
    }
    return false
}

private const val TARGET_LOCK_ACQUIRE_THRESHOLD = 0.48f
private const val TARGET_LOCK_RELEASE_THRESHOLD = 0.24f
private const val TARGET_LOCK_SWITCH_MARGIN = 0.16f
private const val TARGET_BACKGROUND_PRIOR = 0.22f

/**
 * 屏幕可点击控件的平坦几何快照（无文本、无 Android 对象引用、热路径零分配）。
 * 构建完成后按面积升序排列并标记包含更小子控件的父容器，确保嵌套卡片中的小按钮优先胜出。
 */
internal class TargetRectSnapshot(
    val capacity: Int = TARGET_SNAPSHOT_MAX_COUNT,
) {
    val left = FloatArray(capacity)
    val top = FloatArray(capacity)
    val right = FloatArray(capacity)
    val bottom = FloatArray(capacity)
    val area = FloatArray(capacity)
    val minDim = FloatArray(capacity)
    val hasSmallerChild = BooleanArray(capacity)

    var count: Int = 0
        private set
    var generation: Int = 0
        private set

    fun clear() {
        count = 0
        generation++
    }

    fun beginBuild() {
        count = 0
    }

    fun addRect(
        l: Float,
        t: Float,
        r: Float,
        b: Float,
        density: Float,
        screenAreaPx: Float = 0f,
    ): Boolean {
        if (count >= capacity) return false
        if (!l.isFinite() || !t.isFinite() || !r.isFinite() || !b.isFinite()) return false
        val w = r - l
        val h = b - t
        if (w <= 1f || h <= 1f) return false
        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val wDp = w / safeDensity
        val hDp = h / safeDensity
        val shortDp = minOf(wDp, hDp)
        val longDp = maxOf(wDp, hDp)
        val fitsCompact = wDp <= TARGET_SNAP_MAX_WIDTH_DP && hDp <= TARGET_SNAP_MAX_HEIGHT_DP
        val fitsSlimBar = shortDp <= TARGET_SNAP_SLIM_MAX_SHORT_DP && longDp <= TARGET_SNAP_SLIM_MAX_LONG_DP
        if (!fitsCompact && !fitsSlimBar) {
            return false
        }
        val rectArea = w * h
        if (screenAreaPx > 1f && rectArea > screenAreaPx * TARGET_SNAP_MAX_SCREEN_AREA_FRACTION) {
            return false
        }
        val idx = count++
        left[idx] = l
        top[idx] = t
        right[idx] = r
        bottom[idx] = b
        area[idx] = rectArea
        minDim[idx] = minOf(w, h)
        hasSmallerChild[idx] = false
        return true
    }

    /**
     * 按面积升序原地插入排序，并标记严格包裹更小子节点的父容器。
     */
    fun finishBuild() {
        for (i in 1 until count) {
            val l = left[i]
            val t = top[i]
            val r = right[i]
            val b = bottom[i]
            val a = area[i]
            val m = minDim[i]
            var j = i - 1
            while (j >= 0 && area[j] > a) {
                left[j + 1] = left[j]
                top[j + 1] = top[j]
                right[j + 1] = right[j]
                bottom[j + 1] = bottom[j]
                area[j + 1] = area[j]
                minDim[j + 1] = minDim[j]
                j--
            }
            left[j + 1] = l
            top[j + 1] = t
            right[j + 1] = r
            bottom[j + 1] = b
            area[j + 1] = a
            minDim[j + 1] = m
        }

        for (i in 0 until count) {
            var parentOfSmaller = false
            val li = left[i]
            val ti = top[i]
            val ri = right[i]
            val bi = bottom[i]
            val ai = area[i]
            for (j in 0 until i) {
                if (area[j] >= ai * 0.90f) break
                val interW = minOf(ri, right[j]) - maxOf(li, left[j])
                if (interW <= 0f) continue
                val interH = minOf(bi, bottom[j]) - maxOf(ti, top[j])
                if (interH <= 0f) continue
                if (interW * interH >= area[j] * 0.85f) {
                    parentOfSmaller = true
                    break
                }
            }
            hasSmallerChild[i] = parentOfSmaller
        }
        generation++
    }

    fun containsPoint(index: Int, x: Float, y: Float): Boolean =
        index in 0 until count &&
            x >= left[index] && x <= right[index] &&
            y >= top[index] && y <= bottom[index]

    fun distanceToRect(index: Int, x: Float, y: Float): Float {
        val cx = x.coerceIn(left[index], right[index])
        val cy = y.coerceIn(top[index], bottom[index])
        return hypot(x - cx, y - cy)
    }
}

/** 可复用的目标预测单步输出（热路径零分配）。 */
internal class TargetStepResult {
    var dx: Float = 0f
    var dy: Float = 0f
    var lockedIndex: Int = -1
    var confidence: Float = 0f
    var insideLocked: Boolean = false
    var gainApplied: Float = 1f

    fun setPassthrough(stepDx: Float, stepDy: Float) {
        dx = stepDx
        dy = stepDy
        lockedIndex = -1
        confidence = 0f
        insideLocked = false
        gainApplied = 1f
    }
}

/**
 * 贝叶斯运动学目标意图预测器 + 运动空间命中区扩大器（Motor-Space Target Expansion）：
 * - 改进 Fitts 两阶段运动识别：高速未减速路过时增益维持 1.0× 不发黏；接近减速或慢速微瞄时平滑扩宽有效宽度 W_e；
 * - 前向锥角与离开检测：背离目标或主动移出按钮时阻力瞬间归零；
 * - 叶子小目标优先 + Fitts 难度加权：大卡片不吞小图标，微型控件获得更强稳态助力；
 * - 贝叶斯后验累积与迟滞防抖：相邻密集图标间不来回横跳；
 * - dt 归一化纯前向引导：60/120/240Hz 手感一致，且绝不反向拉扯光标。
 */
internal class TargetIntentPredictor(
    maxTargets: Int = TARGET_SNAPSHOT_MAX_COUNT,
) {
    private val beliefs = FloatArray(maxTargets)
    private val posteriors = FloatArray(maxTargets)
    private var seenGeneration = -1
    private var peakSpeedDp = 0f

    var lockedIndex: Int = -1
        private set
    var lockConfidence: Float = 0f
        private set
    var insideLockedTarget: Boolean = false
        private set

    /** 提供给震颤滤波器的反向耦合强度：光标高置信度停留在锁定目标内时增强终端稳态阻尼。 */
    val terminalLockBoost: Float
        get() = if (lockedIndex >= 0 && insideLockedTarget && lockConfidence >= 0.45f) {
            smoothRamp(lockConfidence, 0.45f, 0.85f)
        } else {
            0f
        }

    fun reset() {
        clearLock()
        peakSpeedDp = 0f
        seenGeneration = -1
    }

    fun onStrokeStart() {
        clearLock()
        peakSpeedDp = 0f
    }

    fun onStrokeEnd() {
        clearLock()
        peakSpeedDp = 0f
    }

    fun onTargetsInvalidated() {
        clearLock()
    }

    fun clearLock() {
        beliefs.fill(0f)
        posteriors.fill(0f)
        lockedIndex = -1
        lockConfidence = 0f
        insideLockedTarget = false
    }

    fun step(
        cursorX: Float,
        cursorY: Float,
        stepDxPx: Float,
        stepDyPx: Float,
        velXDpPerSec: Float,
        velYDpPerSec: Float,
        dtSec: Float,
        density: Float,
        snapshot: TargetRectSnapshot,
        tremorConfidence: Float = 0f,
        out: TargetStepResult,
    ) {
        if (!cursorX.isFinite() || !cursorY.isFinite() ||
            !stepDxPx.isFinite() || !stepDyPx.isFinite() ||
            snapshot.count <= 0
        ) {
            clearLock()
            out.setPassthrough(
                if (stepDxPx.isFinite()) stepDxPx else 0f,
                if (stepDyPx.isFinite()) stepDyPx else 0f,
            )
            return
        }

        if (seenGeneration != snapshot.generation) {
            clearLock()
            seenGeneration = snapshot.generation
        }

        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0.0015f, 0.10f) else 0.016f
        val safeTremor = if (tremorConfidence.isFinite()) tremorConfidence.coerceIn(0f, 1f) else 0f
        val vx = if (velXDpPerSec.isFinite()) velXDpPerSec else (stepDxPx / safeDensity) / dt
        val vy = if (velYDpPerSec.isFinite()) velYDpPerSec else (stepDyPx / safeDensity) / dt
        val speed = hypot(vx, vy)
        val stepMag = hypot(stepDxPx, stepDyPx)

        // 更新峰值速度与 Fitts 两阶段（弹道冲刺 vs 减速微瞄）因子
        if (speed > peakSpeedDp) {
            peakSpeedDp = speed
        } else {
            peakSpeedDp = maxOf(speed, peakSpeedDp * exp(-dt / 0.45f))
        }
        val slowFactor = 1f - smoothRamp(speed, 130f, 360f)
        val decelRatio = if (peakSpeedDp > 160f) (1f - speed / peakSpeedDp).coerceIn(0f, 1f) else 0f
        val decelFactor = smoothRamp(decelRatio, 0.15f, 0.55f) * (1f - smoothRamp(speed, 260f, 480f))
        val homingFactor = maxOf(slowFactor, decelFactor).coerceIn(0f, 1f)

        val hasDir: Boolean
        val dirX: Float
        val dirY: Float
        if (speed > 12f) {
            hasDir = true
            dirX = vx / speed
            dirY = vy / speed
        } else if (stepMag > 0.25f) {
            hasDir = true
            dirX = stepDxPx / stepMag
            dirY = stepDyPx / stepMag
        } else {
            hasDir = false
            dirX = 0f
            dirY = 0f
        }

        val lookaheadPx = (36f + (speed * 0.075f).coerceAtMost(64f)) * safeDensity
        val alphaUp = computeVrrEmaAlpha(dt, 0.045f)
        val alphaDown = computeVrrEmaAlpha(dt, 0.028f)
        val count = snapshot.count.coerceAtMost(beliefs.size)

        var sumBelief = 0f
        for (i in 0 until count) {
            val l = snapshot.left[i]
            val t = snapshot.top[i]
            val r = snapshot.right[i]
            val b = snapshot.bottom[i]
            val nearX = cursorX.coerceIn(l, r)
            val nearY = cursorY.coerceIn(t, b)
            val toNx = nearX - cursorX
            val toNy = nearY - cursorY
            val distPx = hypot(toNx, toNy)

            val likelihood: Float
            if (distPx > lookaheadPx) {
                likelihood = 0f
            } else {
                val cx = (l + r) * 0.5f
                val cy = (t + b) * 0.5f
                val rectW = r - l
                val rectH = b - t
                val toCx = cx - cursorX
                val toCy = cy - cursorY
                val distCenter = hypot(toCx, toCy)
                val minDimDp = snapshot.minDim[i] / safeDensity
                // 方向感知有效宽度：沿细长条/全宽行垂直接近时按窄边计难，沿长边横向滑过时减轻干扰
                val effectiveDimDp = if (hasDir) {
                    (rectW * abs(dirX) + rectH * abs(dirY)) / safeDensity
                } else {
                    minDimDp
                }
                val fittsWeight = (44f / effectiveDimDp.coerceIn(18f, 160f)).coerceIn(0.32f, 1.85f)
                val leafWeight = if (snapshot.hasSmallerChild[i]) 0.30f else 1.0f

                if (distPx <= 0.001f) {
                    val leaveFactor = computeInsideRetention(
                        cursorX, cursorY, cx, cy, rectW, rectH,
                        hasDir, dirX, dirY, speed, safeTremor,
                    )
                    likelihood = leaveFactor * fittsWeight * leafWeight
                } else {
                    val alignNear = if (hasDir) (dirX * toNx + dirY * toNy) / distPx else 0.5f
                    val alignCenter = if (hasDir && distCenter > 1f) (dirX * toCx + dirY * toCy) / distCenter else alignNear
                    val bestAlign = maxOf(alignNear, alignCenter)
                    if (hasDir && bestAlign <= 0.15f) {
                        likelihood = 0f
                    } else {
                        val alignScore = if (hasDir) smoothRamp(bestAlign, 0.15f, 0.85f) else 0.5f
                        val distNorm = distPx / (32f * safeDensity)
                        val distScore = exp(-distNorm * distNorm)
                        val lateralScore = if (hasDir) {
                            val perpPx = abs(toCx * (-dirY) + toCy * dirX)
                            val halfSpan = 0.5f * (rectW * abs(dirY) + rectH * abs(dirX))
                            val lateralMargin = (perpPx - halfSpan).coerceAtLeast(0f) / (18f * safeDensity)
                            exp(-lateralMargin * lateralMargin)
                        } else {
                            1f
                        }
                        likelihood = distScore * lateralScore * alignScore * fittsWeight * leafWeight
                    }
                }
            }

            // 光标已在小目标内部且低速稳态微调时允许首帧即建立置信度，避免微调起步滞后
            val cur = beliefs[i]
            val next = if (distPx <= 0.001f && likelihood > 0.35f && homingFactor > 0.5f && cur < likelihood) {
                maxOf(cur + (likelihood - cur) * alphaUp, likelihood * 0.78f)
            } else {
                val a = if (likelihood >= cur) alphaUp else alphaDown
                cur + (likelihood - cur) * a
            }
            beliefs[i] = if (next < 0.001f) 0f else next
            sumBelief += beliefs[i]
        }

        // 归一化为贝叶斯后验（加入背景先验，防止远距弱候选被放大为 1.0）
        val denom = sumBelief + TARGET_BACKGROUND_PRIOR
        var bestIdx = -1
        var bestPost = 0f
        for (i in 0 until count) {
            val p = beliefs[i] / denom
            posteriors[i] = p
            if (p > bestPost) {
                bestPost = p
                bestIdx = i
            }
        }

        // 迟滞锁定更新
        if (lockedIndex >= count) {
            lockedIndex = -1
        }
        if (lockedIndex >= 0) {
            val curPost = posteriors[lockedIndex]
            if (curPost < TARGET_LOCK_RELEASE_THRESHOLD) {
                lockedIndex = if (bestPost >= TARGET_LOCK_ACQUIRE_THRESHOLD) bestIdx else -1
            } else if (bestIdx >= 0 && bestIdx != lockedIndex &&
                bestPost >= TARGET_LOCK_ACQUIRE_THRESHOLD &&
                bestPost >= curPost + TARGET_LOCK_SWITCH_MARGIN
            ) {
                lockedIndex = bestIdx
            }
        } else if (bestIdx >= 0 && bestPost >= TARGET_LOCK_ACQUIRE_THRESHOLD) {
            lockedIndex = bestIdx
        }

        if (lockedIndex < 0) {
            lockConfidence = 0f
            insideLockedTarget = false
            out.setPassthrough(stepDxPx, stepDyPx)
            return
        }

        val li = lockedIndex
        lockConfidence = posteriors[li].coerceIn(0f, 1f)
        val l = snapshot.left[li]
        val t = snapshot.top[li]
        val r = snapshot.right[li]
        val b = snapshot.bottom[li]
        val cx = (l + r) * 0.5f
        val cy = (t + b) * 0.5f
        val rectW = r - l
        val rectH = b - t
        val nearX = cursorX.coerceIn(l, r)
        val nearY = cursorY.coerceIn(t, b)
        val distPx = hypot(nearX - cursorX, nearY - cursorY)
        val inside = distPx <= 0.001f
        insideLockedTarget = inside

        // 离开判断：目标外背离立即放行；目标内主动外推平滑放行
        val retention = if (inside) {
            computeInsideRetention(
                cursorX, cursorY, cx, cy, rectW, rectH,
                hasDir, dirX, dirY, speed, safeTremor,
            )
        } else if (hasDir) {
            val toNx = nearX - cursorX
            val toNy = nearY - cursorY
            val align = (dirX * toNx + dirY * toNy) / distPx.coerceAtLeast(1f)
            smoothRamp(align, 0.15f, 0.70f)
        } else {
            1f
        }

        val prox = (1f - distPx / (34f * safeDensity)).coerceIn(0f, 1f)
        val minDimDp = snapshot.minDim[li] / safeDensity
        val effectiveDimDp = if (hasDir) {
            (rectW * abs(dirX) + rectH * abs(dirY)) / safeDensity
        } else {
            minDimDp
        }
        val fittsGainFactor = (44f / effectiveDimDp.coerceIn(22f, 160f)).coerceIn(0.35f, 1.25f)
        val assist = (lockConfidence * homingFactor * prox * retention * fittsGainFactor).coerceIn(0f, 1f)

        // 运动空间扩大（Motor-Space Expansion）：压低有效 CD Gain，使触控板物理宽度 W_e 放大
        val gain = (1f - 0.58f * assist).coerceIn(0.38f, 1f)
        var adjDx = stepDxPx * gain
        var adjDy = stepDyPx * gain

        // dt 归一化、仅前向的柔和向心引导（绝不反向拉扯，且不主动脱离用户自身位移尺度）
        if (!inside && assist > 0.08f && stepMag > 0.05f && speed < 260f) {
            val toCx = cx - cursorX
            val toCy = cy - cursorY
            val steerScale = computeVrrEmaAlpha(dt, 0.22f) * assist * (1f - smoothRamp(speed, 110f, 260f))
            var steerX = toCx * steerScale
            var steerY = toCy * steerScale
            // 仅保留与用户运动同向或正交（非反向）的分量
            if (steerX * stepDxPx + steerY * stepDyPx < 0f) {
                steerX = 0f
                steerY = 0f
            } else {
                val steerMag = hypot(steerX, steerY)
                val maxSteer = stepMag * 0.45f
                if (steerMag > maxSteer && steerMag > 1e-4f) {
                    val s = maxSteer / steerMag
                    steerX *= s
                    steerY *= s
                }
            }
            adjDx += steerX
            adjDy += steerY
        }

        out.dx = adjDx
        out.dy = adjDy
        out.lockedIndex = li
        out.confidence = lockConfidence
        out.insideLocked = inside
        out.gainApplied = gain
    }

    /**
     * 目标内部保持因子：
     * - 向中心收拢或极慢速微瞄 → 接近 1.0（稳定留在按钮内）；
     * - 越过中心并持续向外滑出 → 平滑降回 0.0（离开不粘手）；
     * - 存在震颤置信度时适度提高逃逸速度门槛，吸收终端意图震颤。
     */
    private fun computeInsideRetention(
        cursorX: Float,
        cursorY: Float,
        cx: Float,
        cy: Float,
        rectW: Float,
        rectH: Float,
        hasDir: Boolean,
        dirX: Float,
        dirY: Float,
        speedDpPerSec: Float,
        tremorConfidence: Float,
    ): Float {
        if (!hasDir) return 1f
        val fromCx = cursorX - cx
        val fromCy = cursorY - cy
        val outwardDot = fromCx * dirX + fromCy * dirY
        // 正在朝中心或刚进入按钮前半区：保持完整助力
        if (outwardDot <= 0f) return 1f
        val halfExtent = (0.5f * (rectW * abs(dirX) + rectH * abs(dirY))).coerceAtLeast(1f)
        val outwardFrac = (outwardDot / halfExtent).coerceIn(0f, 1.5f)
        val escapeSpeedLow = 75f + 85f * tremorConfidence
        val escapeSpeedHigh = 185f + 110f * tremorConfidence
        val speedEscape = smoothRamp(speedDpPerSec, escapeSpeedLow, escapeSpeedHigh)
        val posEscape = smoothRamp(outwardFrac, 0.25f, 0.90f)
        return (1f - posEscape * (0.35f + 0.65f * speedEscape)).coerceIn(0f, 1f)
    }
}
