package io.github.opentouchpad

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sqrt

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
private const val OFF_RAY_MAX_MISS_DP = 5.4f
private const val PARENT_BASE_LEAF_WEIGHT = 0.30f
private const val PARENT_RELAXED_LEAF_WEIGHT = 0.78f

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
        // Deduplicate exact identical bounds before consuming capacity so duplicate accessibility nodes cannot dilute posteriors.
        for (i in 0 until count) {
            if (left[i] == l && top[i] == t && right[i] == r && bottom[i] == b) {
                return true
            }
        }
        if (count >= capacity) return false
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
    private var fastSpeedDp = 0f
    private var slowSpeedDp = 0f
    private var hasPrevSpeed = false
    private var smoothedAccelDpPerSec2 = 0f
    private var lastHomingFactor = 0f
    private var lastLockRetention = 0f
    private var outwardDurationSec = 0f
    private var escapeTargetIndex = -1
    private var escapeDirX = 0f
    private var escapeDirY = 0f
    private var escapeActive = false
    private var stopDurationSec = 0f
    private var rayIntersects = false
    private var rayClosestS = 0f
    private var rayMissPx = 0f
    private var rayBestDistSq = 0f

    var lockedIndex: Int = -1
        private set
    var lockConfidence: Float = 0f
        private set
    var insideLockedTarget: Boolean = false
        private set

    /** 提供给震颤滤波器的反向耦合强度：光标高置信度停留在锁定目标内时增强终端稳态阻尼。 */
    val terminalLockBoost: Float
        get() = if (lockedIndex >= 0 && insideLockedTarget && lockConfidence >= 0.45f) {
            smoothRamp(lockConfidence, 0.45f, 0.85f) * lastHomingFactor * lastLockRetention
        } else {
            0f
        }

    fun reset() {
        clearLock()
        resetKinematics()
        seenGeneration = -1
    }

    fun onStrokeStart() {
        clearLock()
        resetKinematics()
    }

    fun onStrokeEnd() {
        clearLock()
        resetKinematics()
    }

    private fun resetKinematics() {
        fastSpeedDp = 0f
        slowSpeedDp = 0f
        hasPrevSpeed = false
        smoothedAccelDpPerSec2 = 0f
    }

    fun onTargetsInvalidated() {
        clearLock()
        resetKinematics()
    }

    fun clearLock() {
        beliefs.fill(0f)
        posteriors.fill(0f)
        lockedIndex = -1
        lockConfidence = 0f
        insideLockedTarget = false
        lastHomingFactor = 0f
        lastLockRetention = 0f
        clearEscapeLatch()
        stopDurationSec = 0f
    }

    private fun clearEscapeLatch() {
        escapeTargetIndex = -1
        escapeDirX = 0f
        escapeDirY = 0f
        escapeActive = false
        outwardDurationSec = 0f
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
            resetKinematics()
            out.setPassthrough(
                if (stepDxPx.isFinite()) stepDxPx else 0f,
                if (stepDyPx.isFinite()) stepDyPx else 0f,
            )
            return
        }

        if (seenGeneration != snapshot.generation) {
            clearLock()
            resetKinematics()
            seenGeneration = snapshot.generation
        }

        val safeDensity = if (density.isFinite()) density.coerceAtLeast(1f) else 1f
        val dt = if (dtSec.isFinite()) dtSec.coerceIn(0.0015f, 0.10f) else 0.016f
        val safeTremor = if (tremorConfidence.isFinite()) tremorConfidence.coerceIn(0f, 1f) else 0f
        val stepMag = hypot(stepDxPx, stepDyPx)
        val rawStepVx = (stepDxPx / safeDensity) / dt
        val rawStepVy = (stepDyPx / safeDensity) / dt
        val stepSpeed = hypot(rawStepVx, rawStepVy)
        val hasHintVel = velXDpPerSec.isFinite() && velYDpPerSec.isFinite()
        val hintVx = if (hasHintVel) velXDpPerSec else rawStepVx
        val hintVy = if (hasHintVel) velYDpPerSec else rawStepVy
        val hintSpeed = hypot(hintVx, hintVy)

        // 密度/采样率无关停步保护：避免陈旧平滑速度在无真实位移时继续锁定、刹车或输出终端增强
        if (stepMag <= 1e-5f || stepSpeed <= 0.5f) {
            stopDurationSec += dt
            val insideCur = lockedIndex in 0 until snapshot.count &&
                snapshot.containsPoint(lockedIndex, cursorX, cursorY)
            // 仅在目标内伴随震颤且处于极短换向波峰帧时暂留锁定，防止终端耦合逐帧闪烁
            val keepTremorHold = insideCur && safeTremor >= 0.15f &&
                stopDurationSec <= 0.025f && hintSpeed <= 80f
            if (!keepTremorHold) {
                clearLock()
                resetKinematics()
            }
            out.setPassthrough(stepDxPx, stepDyPx)
            return
        }
        stopDurationSec = 0f

        // 始终以真实步向作为几何与正交纠偏基准；低速真实反向同样丢弃陈旧提示速度
        val dirX = stepDxPx / stepMag
        val dirY = stepDyPx / stepMag
        val speed: Float
        if (hasHintVel && hintSpeed > 12f) {
            val dirDot = (rawStepVx * hintVx + rawStepVy * hintVy) / (stepSpeed * hintSpeed)
            if (dirDot < 0.30f) {
                speed = stepSpeed
                if (dirDot < 0f) {
                    resetKinematics()
                }
            } else if (stepSpeed >= hintSpeed) {
                speed = stepSpeed
            } else {
                speed = stepSpeed * 0.65f + hintSpeed * 0.35f
            }
        } else {
            speed = stepSpeed
        }

        // Smooth speed into fast/slow envelopes before differentiating so small alternating speed noise
        // cannot saturate per-frame acceleration clamps and cancel out sustained deceleration.
        if (hasPrevSpeed) {
            fastSpeedDp += (speed - fastSpeedDp) * computeVrrEmaAlpha(dt, 0.010f)
            slowSpeedDp += (speed - slowSpeedDp) * computeVrrEmaAlpha(dt, 0.028f)
            val instAccel = ((fastSpeedDp - slowSpeedDp) / 0.018f).coerceIn(-340f, 340f)
            smoothedAccelDpPerSec2 += (instAccel - smoothedAccelDpPerSec2) * computeVrrEmaAlpha(dt, 0.045f)
        } else {
            fastSpeedDp = speed
            slowSpeedDp = speed
            smoothedAccelDpPerSec2 = 0f
            hasPrevSpeed = true
        }

        val slowFactor = 1f - smoothRamp(speed, 110f, 225f)
        val decelFactor = smoothRamp(-smoothedAccelDpPerSec2, 130f, 260f) * (1f - smoothRamp(speed, 265f, 400f))
        val homingFactor = maxOf(slowFactor, decelFactor).coerceIn(0f, 1f)
        if (homingFactor < 0.05f) {
            clearLock()
            out.setPassthrough(stepDxPx, stepDyPx)
            return
        }

        val lookaheadPx = (36f + (speed * 0.075f).coerceAtMost(64f)) * safeDensity
        val directRayLenPx = lookaheadPx + (speed * 0.12f).coerceAtMost(28f) * safeDensity
        val offRayAimFactor = maxOf(
            1f - smoothRamp(speed, 85f, 130f),
            decelFactor * (1f - smoothRamp(speed, 110f, 175f)),
        ).coerceIn(0f, 1f)
        val alphaUp = computeVrrEmaAlpha(dt, 0.045f)
        val alphaDown = computeVrrEmaAlpha(dt, 0.028f)
        val count = snapshot.count.coerceAtMost(beliefs.size)

        // 独立维护外移脱离门闩：避免在同一大目标内锁释放后因计时清零而再次锁定并重新发黏
        if (escapeTargetIndex >= 0) {
            if (escapeTargetIndex >= count || !snapshot.containsPoint(escapeTargetIndex, cursorX, cursorY)) {
                clearEscapeLatch()
            } else {
                val ecx = (snapshot.left[escapeTargetIndex] + snapshot.right[escapeTargetIndex]) * 0.5f
                val ecy = (snapshot.top[escapeTargetIndex] + snapshot.bottom[escapeTargetIndex]) * 0.5f
                val outwardDot = (cursorX - ecx) * dirX + (cursorY - ecy) * dirY
                val alignEscape = dirX * escapeDirX + dirY * escapeDirY
                if (outwardDot <= 0f || alignEscape < 0.25f || safeTremor >= 0.35f) {
                    clearEscapeLatch()
                } else if (!escapeActive) {
                    if (speed > 55f) {
                        outwardDurationSec = (outwardDurationSec + dt).coerceAtMost(0.5f)
                        if (outwardDurationSec >= 0.24f) {
                            escapeActive = true
                        }
                    } else {
                        outwardDurationSec = (outwardDurationSec - dt * 2f).coerceAtLeast(0f)
                    }
                }
            }
        }

        // O(n) zero-alloc leaf pre-pass using squared-distance early screening and slab-only ray entry distance.
        val directRayLenSq = directRayLenPx * directRayLenPx
        var nearestLeafDistSq = Float.POSITIVE_INFINITY
        var nearestDirectLeafDistPx = Float.POSITIVE_INFINITY
        for (i in 0 until count) {
            if (snapshot.hasSmallerChild[i]) continue
            val l = snapshot.left[i]
            val t = snapshot.top[i]
            val r = snapshot.right[i]
            val b = snapshot.bottom[i]
            val ex = cursorX - cursorX.coerceIn(l, r)
            val ey = cursorY - cursorY.coerceIn(t, b)
            val distSq = ex * ex + ey * ey
            if (distSq < nearestLeafDistSq) nearestLeafDistSq = distSq
            if (distSq <= 1e-6f) {
                nearestDirectLeafDistPx = 0f
            } else if (distSq <= directRayLenSq) {
                val entryS = intersectRayRect(cursorX, cursorY, dirX, dirY, directRayLenPx, l, t, r, b)
                if (entryS >= 0f && entryS < nearestDirectLeafDistPx) {
                    nearestDirectLeafDistPx = entryS
                }
            }
        }
        val parentRelaxGate = if (nearestDirectLeafDistPx > directRayLenPx) {
            val nearestLeafDistDp = if (nearestLeafDistSq.isFinite()) sqrt(nearestLeafDistSq) / safeDensity else Float.POSITIVE_INFINITY
            smoothRamp(nearestLeafDistDp, 18f, 36f) *
                (1f - smoothRamp(speed, 70f, 110f)) * homingFactor
        } else {
            0f
        }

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
            val outside = distPx > 0.001f
            val approachCos = if (outside) (dirX * toNx + dirY * toNy) / distPx else 1f

            var forceZeroBelief = false
            val likelihood: Float
            if (distPx > lookaheadPx || (outside && approachCos < 0.15f)) {
                likelihood = 0f
                forceZeroBelief = true
            } else if (!outside && i == escapeTargetIndex && escapeActive) {
                likelihood = 0f
                forceZeroBelief = true
            } else {
                val cx = (l + r) * 0.5f
                val cy = (t + b) * 0.5f
                val rectW = r - l
                val rectH = b - t
                // 方向感知有效宽度（椭圆投影，45° 旋转不变）：沿细长条垂直接近按窄边计难，沿长边横向滑过减轻干扰
                val effectiveDimDp = hypot(rectW * dirX, rectH * dirY) / safeDensity
                val fittsWeight = (44f / effectiveDimDp.coerceIn(18f, 160f)).coerceIn(0.42f, 1.85f)
                val leafWeight = if (snapshot.hasSmallerChild[i]) {
                    if (!outside) {
                        PARENT_BASE_LEAF_WEIGHT + (PARENT_RELAXED_LEAF_WEIGHT - PARENT_BASE_LEAF_WEIGHT) * parentRelaxGate
                    } else {
                        PARENT_BASE_LEAF_WEIGHT
                    }
                } else {
                    1.0f
                }

                if (!outside) {
                    val holdOutwardSec = if (i == escapeTargetIndex) outwardDurationSec else 0f
                    val leaveFactor = computeInsideRetention(
                        cursorX, cursorY, cx, cy, rectW, rectH,
                        dirX, dirY, speed, safeTremor, holdOutwardSec,
                    )
                    likelihood = leaveFactor * fittsWeight * leafWeight * homingFactor
                } else {
                    computeRayToRect(cursorX, cursorY, dirX, dirY, lookaheadPx, l, t, r, b)
                    val missDp = rayMissPx / safeDensity
                    if (!rayIntersects && (missDp > OFF_RAY_MAX_MISS_DP || approachCos < 0.25f || offRayAimFactor < 0.02f)) {
                        likelihood = 0f
                        if (missDp > OFF_RAY_MAX_MISS_DP || offRayAimFactor < 0.02f) forceZeroBelief = true
                    } else {
                        val distNorm = distPx / (32f * safeDensity)
                        val distScore = exp(-distNorm * distNorm)
                        val lateralScore = if (rayIntersects) {
                            1f
                        } else {
                            val margin = missDp / 5.0f
                            exp(-margin * margin) * offRayAimFactor
                        }
                        val approachReduction = if (rayIntersects) {
                            1f
                        } else {
                            ((distPx - rayMissPx) / distPx.coerceAtLeast(1f)).coerceIn(0f, 1f)
                        }
                        val alignScore = if (rayIntersects) {
                            smoothRamp(approachCos, 0.25f, 0.80f)
                        } else {
                            val cosFloor = 0.45f - 0.20f * smoothRamp(approachReduction, 0.50f, 0.80f)
                            smoothRamp(approachCos, cosFloor, 0.88f) * smoothRamp(approachReduction, 0.45f, 0.85f)
                        }
                        val directSuppress = if (!rayIntersects && nearestDirectLeafDistPx < Float.POSITIVE_INFINITY) {
                            val extraTimeSec = (nearestDirectLeafDistPx - distPx) / (maxOf(20f, speed) * safeDensity)
                            smoothRamp(extraTimeSec, 0.08f, 0.28f)
                        } else {
                            1f
                        }
                        likelihood = distScore * lateralScore * alignScore * fittsWeight * leafWeight * directSuppress
                    }
                }
            }

            // 光标已在小目标内部且低速稳态微调时允许首帧即建立置信度，避免微调起步滞后
            val cur = beliefs[i]
            val next = if (forceZeroBelief) {
                0f
            } else if (!outside && likelihood > 0.35f && homingFactor > 0.5f && cur < likelihood) {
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
            lastHomingFactor = 0f
            lastLockRetention = 0f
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

        // 首次从目标内持续外推时绑定脱离门闩（即使后续锁被释放也不重置，直至离开或转向）
        if (inside && escapeTargetIndex != li) {
            val outwardDot = (cursorX - cx) * dirX + (cursorY - cy) * dirY
            if (outwardDot > 0f && speed > 55f && safeTremor < 0.35f) {
                escapeTargetIndex = li
                escapeDirX = dirX
                escapeDirY = dirY
                escapeActive = false
                outwardDurationSec = dt.coerceAtMost(0.5f)
            }
        }

        // 离开判断：目标外背离立即放行；目标内主动外推平滑放行
        val retention = if (inside) {
            computeInsideRetention(
                cursorX, cursorY, cx, cy, rectW, rectH,
                dirX, dirY, speed, safeTremor,
                if (li == escapeTargetIndex) outwardDurationSec else 0f,
            )
        } else {
            val toNx = nearX - cursorX
            val toNy = nearY - cursorY
            val align = (dirX * toNx + dirY * toNy) / distPx.coerceAtLeast(1f)
            smoothRamp(align, 0.15f, 0.70f)
        }
        lastHomingFactor = homingFactor
        lastLockRetention = retention

        val prox = if (inside) 1f else (1f - distPx / (32f * safeDensity)).coerceIn(0f, 1f)
        val effectiveDimDp = hypot(rectW * dirX, rectH * dirY) / safeDensity
        val fittsGainFactor = (44f / effectiveDimDp.coerceIn(22f, 160f)).coerceIn(0.35f, 1.25f)
        val assist = (lockConfidence * homingFactor * prox * retention * fittsGainFactor).coerceIn(0f, 1f)

        // 目标外仅轻微渐进减速；进入目标后再执行完整运动空间扩大
        val gain = if (inside) {
            (1f - 0.58f * assist).coerceIn(0.38f, 1f)
        } else {
            (1f - 0.20f * assist).coerceIn(0.80f, 1f)
        }
        var adjDx = stepDxPx * gain
        var adjDy = stepDyPx * gain

        // 目标外纯正交有界纠偏：瞄准局部安全内缩框（而非长条远处中心），零额外前推、零反向拉扯
        if (!inside && lockConfidence >= TARGET_LOCK_ACQUIRE_THRESHOLD &&
            homingFactor > 0.08f && speed < 260f
        ) {
            val latProx = (1f - distPx / (42f * safeDensity)).coerceIn(0f, 1f)
            val latAssist = (lockConfidence * homingFactor * latProx * retention * fittsGainFactor).coerceIn(0f, 1f)
            if (latAssist > 0.05f) {
                val insetX = minOf(rectW * 0.25f, 8f * safeDensity)
                val insetY = minOf(rectH * 0.25f, 8f * safeDensity)
                computeRayToRect(
                    cursorX, cursorY, dirX, dirY, lookaheadPx,
                    l + insetX, t + insetY, r - insetX, b - insetY,
                )
                if (!rayIntersects) {
                    val predX = cursorX + dirX * rayClosestS
                    val predY = cursorY + dirY * rayClosestS
                    val safeX = predX.coerceIn(l + insetX, r - insetX)
                    val safeY = predY.coerceIn(t + insetY, b - insetY)
                    val perpX = -dirY
                    val perpY = dirX
                    val latErr = (safeX - predX) * perpX + (safeY - predY) * perpY
                    val steerScale = computeVrrEmaAlpha(dt, 0.10f) * latAssist *
                        (1f - smoothRamp(speed, 130f, 260f)) * offRayAimFactor
                    val rawLatSteer = latErr * steerScale
                    val maxByGain = stepMag * sqrt(maxOf(0f, 1f - gain * gain))
                    val maxSteer = minOf(stepMag * 0.32f, maxByGain, abs(latErr))
                    val latSteer = rawLatSteer.coerceIn(-maxSteer, maxSteer)
                    adjDx += perpX * latSteer
                    adjDy += perpY * latSteer
                }
            }
        }

        out.dx = adjDx
        out.dy = adjDy
        out.lockedIndex = li
        out.confidence = lockConfidence
        out.insideLocked = inside
        out.gainApplied = gain
    }

    /** Zero-alloc 2D ray-segment vs AABB slab intersection; returns entry distance in [0, maxLen], or -1f on miss. */
    private fun intersectRayRect(
        ox: Float,
        oy: Float,
        dx: Float,
        dy: Float,
        maxLen: Float,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
    ): Float {
        var tMin = 0f
        var tMax = maxLen
        if (abs(dx) < 1e-6f) {
            if (ox < l || ox > r) return -1f
        } else {
            val inv = 1f / dx
            val t1 = (l - ox) * inv
            val t2 = (r - ox) * inv
            tMin = maxOf(tMin, minOf(t1, t2))
            tMax = minOf(tMax, maxOf(t1, t2))
            if (tMin > tMax) return -1f
        }
        if (abs(dy) < 1e-6f) {
            if (oy < t || oy > b) return -1f
        } else {
            val inv = 1f / dy
            val t1 = (t - oy) * inv
            val t2 = (b - oy) * inv
            tMin = maxOf(tMin, minOf(t1, t2))
            tMax = minOf(tMax, maxOf(t1, t2))
            if (tMin > tMax) return -1f
        }
        return tMin
    }

    /** 零分配 2D 射线线段到 AABB 的精确相交与最近距离计算（结果写入私有复用字段）。 */
    private fun computeRayToRect(
        ox: Float,
        oy: Float,
        dx: Float,
        dy: Float,
        maxLen: Float,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
    ) {
        val hitS = intersectRayRect(ox, oy, dx, dy, maxLen, l, t, r, b)
        if (hitS >= 0f) {
            rayIntersects = true
            rayClosestS = hitS
            rayMissPx = 0f
            return
        }

        rayIntersects = false
        rayClosestS = 0f
        rayBestDistSq = Float.POSITIVE_INFINITY
        considerRayS(0f, maxLen, ox, oy, dx, dy, l, t, r, b)
        considerRayS(maxLen, maxLen, ox, oy, dx, dy, l, t, r, b)
        if (abs(dx) >= 1e-6f) {
            considerRayS((l - ox) / dx, maxLen, ox, oy, dx, dy, l, t, r, b)
            considerRayS((r - ox) / dx, maxLen, ox, oy, dx, dy, l, t, r, b)
        }
        if (abs(dy) >= 1e-6f) {
            considerRayS((t - oy) / dy, maxLen, ox, oy, dx, dy, l, t, r, b)
            considerRayS((b - oy) / dy, maxLen, ox, oy, dx, dy, l, t, r, b)
        }
        considerRayS((l - ox) * dx + (t - oy) * dy, maxLen, ox, oy, dx, dy, l, t, r, b)
        considerRayS((r - ox) * dx + (t - oy) * dy, maxLen, ox, oy, dx, dy, l, t, r, b)
        considerRayS((l - ox) * dx + (b - oy) * dy, maxLen, ox, oy, dx, dy, l, t, r, b)
        considerRayS((r - ox) * dx + (b - oy) * dy, maxLen, ox, oy, dx, dy, l, t, r, b)
        rayMissPx = sqrt(rayBestDistSq)
    }

    private fun considerRayS(
        sRaw: Float,
        maxLen: Float,
        ox: Float,
        oy: Float,
        dx: Float,
        dy: Float,
        l: Float,
        t: Float,
        r: Float,
        b: Float,
    ) {
        val s = sRaw.coerceIn(0f, maxLen)
        val px = ox + dx * s
        val py = oy + dy * s
        val ex = px - px.coerceIn(l, r)
        val ey = py - py.coerceIn(t, b)
        val dSq = ex * ex + ey * ey
        if (dSq < rayBestDistSq) {
            rayBestDistSq = dSq
            rayClosestS = s
        }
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
        dirX: Float,
        dirY: Float,
        speedDpPerSec: Float,
        tremorConfidence: Float,
        outwardSec: Float,
    ): Float {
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
        val sustainedEscape = if (tremorConfidence < 0.35f) {
            smoothRamp(outwardSec, 0.08f, 0.24f) * (1f - tremorConfidence / 0.35f)
        } else {
            0f
        }
        val baseRetention = 1f - posEscape * (0.35f + 0.65f * speedEscape)
        return (baseRetention * (1f - sustainedEscape)).coerceIn(0f, 1f)
    }
}
