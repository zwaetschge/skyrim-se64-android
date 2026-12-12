package com.plum.se64;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * NexusPlay / DroidDeck-grade motion & atmosphere engine for the Skyrim SE64 Android Launcher.
 *
 * <p>Implements five native 120Hz-ready Canvas/Choreographer primitives (pure Java, zero external deps):
 * <ol>
 *   <li>{@link AmbientBackdropView}: Blurred user-save artwork crossfade + per-tab atmospheric
 *       glow + subtle drifting Skyrim snow/ember particles (auto-paused when backgrounded).</li>
 *   <li>{@link RailGlideView}: Shared damped-spring gold selection bar gliding between nav rail items.</li>
 *   <li>{@link FocusGlideOverlay}: Global 4-edge elastic antique-gold controller focus frame with
 *       lead/trail stretch physics (visible automatically on D-pad/stick/keyboard, hidden on touch).</li>
 *   <li>{@link LaunchFloodOverlay}: Radial obsidian-gold launch flood expanding from the Play CTA.</li>
 *   <li>{@link ConsoleActionBar}: Dynamic controller glyph / touch hint footer bar.</li>
 * </ol>
 */
final class Se64LauncherMotion {

    private Se64LauncherMotion() {}

    static boolean isReducedMotion(Context ctx) {
        try {
            float scale = Settings.Global.getFloat(
                    ctx.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1.0f);
            return scale == 0f;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static int blendColor(int c0, int c1, float t) {
        if (t <= 0f) return c0;
        if (t >= 1f) return c1;
        int a = Math.round(Color.alpha(c0) + (Color.alpha(c1) - Color.alpha(c0)) * t);
        int r = Math.round(Color.red(c0) + (Color.red(c1) - Color.red(c0)) * t);
        int g = Math.round(Color.green(c0) + (Color.green(c1) - Color.green(c0)) * t);
        int b = Math.round(Color.blue(c0) + (Color.blue(c1) - Color.blue(c0)) * t);
        return Color.argb(a, r, g, b);
    }

    /** 1D damped harmonic oscillator step (semi-implicit Euler, clamped dt for frame-drop safety). */
    static final class Spring1D {
        float value;
        float velocity;
        float target;
        final float stiffness;
        final float damping;
        boolean initialized;

        Spring1D(float stiffness, float damping) {
            this.stiffness = stiffness;
            this.damping = damping;
        }

        void snap(float v) {
            value = v;
            target = v;
            velocity = 0f;
            initialized = true;
        }

        void setTarget(float t, boolean immediate) {
            if (!initialized || immediate) {
                snap(t);
            } else {
                target = t;
            }
        }

        /** Advances spring by dtSec; returns true if still moving. */
        boolean step(float dtSec) {
            if (!initialized) return false;
            float dt = Math.min(dtSec, 0.032f);
            float force = -stiffness * (value - target) - damping * velocity;
            velocity += force * dt;
            value += velocity * dt;
            if (Math.abs(value - target) < 0.35f && Math.abs(velocity) < 1.2f) {
                value = target;
                velocity = 0f;
                return false;
            }
            return true;
        }
    }

    /* ===================================================================== *
     * 1. Living Ambient Artwork Backdrop + Per-Tab Mood + Skyrim Particles  *
     * ===================================================================== */

    static final class AmbientBackdropView extends View {
        /* Per-tab subtle atmospheric tint colors: Start, Options, Co-op, Mods, Data */
        private static final int[] TAB_MOODS = {
                0x34D4AD5A, // Warm antique gold hearth
                0x285A8EC8, // Glacial Nordic steel-blue
                0x2A4BA896, // Aurora emerald/teal
                0x2B9474C8, // Arcane amethyst-gold
                0x28A6824C  // Aged parchment bronze
        };

        private static final int PARTICLE_COUNT = 26;

        private final float d;
        private final boolean reducedMotion;
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint artPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
        private final Paint scrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint particlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        private final float[] px = new float[PARTICLE_COUNT];
        private final float[] py = new float[PARTICLE_COUNT];
        private final float[] pvx = new float[PARTICLE_COUNT];
        private final float[] pvy = new float[PARTICLE_COUNT];
        private final float[] pr = new float[PARTICLE_COUNT];
        private final float[] pAlpha = new float[PARTICLE_COUNT];
        private final boolean[] pGold = new boolean[PARTICLE_COUNT];

        private Bitmap artBitmap;
        private float artAlpha = 0f;
        private long artFadeStartMs = 0L;

        private int prevMood = TAB_MOODS[0];
        private int targetMood = TAB_MOODS[0];
        private long moodStartMs = 0L;

        private boolean running = false;
        private long lastFrameMs = 0L;
        private float driftPhase = 0f;
        private final RectF dstRect = new RectF();

        private final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!running) return;
                stepAndInvalidate();
                postDelayed(this, 33L); // Smooth 30fps ambient motion — negligible battery/GPU cost
            }
        };

        AmbientBackdropView(Context ctx, float density) {
            super(ctx);
            this.d = density;
            this.reducedMotion = isReducedMotion(ctx);
            setFocusable(false);
            setClickable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

            // Deterministic pseudo-random snow/ember field (no Math.random jitter across launches)
            long seed = 0x53453634L;
            for (int i = 0; i < PARTICLE_COUNT; i++) {
                seed = seed * 6364136223846793005L + 1442695040888963407L;
                px[i] = ((seed >>> 33) & 0xFFFF) / 65535f;
                seed = seed * 6364136223846793005L + 1442695040888963407L;
                py[i] = ((seed >>> 33) & 0xFFFF) / 65535f;
                seed = seed * 6364136223846793005L + 1442695040888963407L;
                float u = ((seed >>> 33) & 0xFFFF) / 65535f;
                pGold[i] = (i % 3 == 0);
                pr[i] = (1.1f + u * 2.1f) * d;
                pAlpha[i] = 0.14f + u * 0.28f;
                // Embers drift gently upward; snowflakes drift gently down-right
                pvx[i] = (pGold[i] ? 0.004f : 0.007f) * (0.5f + u);
                pvy[i] = pGold[i] ? -(0.006f + u * 0.009f) : (0.007f + u * 0.011f);
            }
        }

        void setAmbientArtwork(Bitmap blurred) {
            if (blurred == artBitmap) return;
            artBitmap = blurred;
            if (reducedMotion) {
                artAlpha = blurred != null ? 1f : 0f;
            } else {
                artAlpha = 0f;
                artFadeStartMs = SystemClock.uptimeMillis();
            }
            invalidate();
        }

        void setTabMood(int tabIdx) {
            int next = TAB_MOODS[Math.max(0, Math.min(TAB_MOODS.length - 1, tabIdx))];
            if (next == targetMood) return;
            prevMood = currentMoodColor();
            targetMood = next;
            moodStartMs = SystemClock.uptimeMillis();
            invalidate();
        }

        void setActive(boolean active) {
            if (active == running) return;
            running = active;
            removeCallbacks(tick);
            if (running && !reducedMotion) {
                lastFrameMs = SystemClock.uptimeMillis();
                post(tick);
            } else {
                invalidate();
            }
        }

        @Override protected void onDetachedFromWindow() {
            setActive(false);
            super.onDetachedFromWindow();
        }

        private int currentMoodColor() {
            if (reducedMotion || moodStartMs == 0L) return targetMood;
            float t = Math.min(1f, (SystemClock.uptimeMillis() - moodStartMs) / 480f);
            float ease = 1f - (1f - t) * (1f - t);
            return blendColor(prevMood, targetMood, ease);
        }

        private void stepAndInvalidate() {
            long now = SystemClock.uptimeMillis();
            float dt = Math.min(0.06f, Math.max(0.001f, (now - lastFrameMs) / 1000f));
            lastFrameMs = now;
            driftPhase += dt * 0.18f;

            if (artBitmap != null && artAlpha < 1f) {
                artAlpha = Math.min(1f, (now - artFadeStartMs) / 680f);
            }
            for (int i = 0; i < PARTICLE_COUNT; i++) {
                px[i] += pvx[i] * dt + (float) Math.sin(driftPhase * 2.2f + i) * 0.002f * dt;
                py[i] += pvy[i] * dt;
                if (px[i] > 1.04f) px[i] = -0.04f;
                if (px[i] < -0.04f) px[i] = 1.04f;
                if (py[i] > 1.04f) py[i] = -0.04f;
                if (py[i] < -0.04f) py[i] = 1.04f;
            }
            invalidate();
        }

        @Override protected void onDraw(Canvas c) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            // 1. Deep obsidian base gradient
            bgPaint.setShader(new LinearGradient(
                    0, 0, w * 0.6f, h,
                    new int[]{0xFF0A0D13, 0xFF0E131B, 0xFF080A0F},
                    new float[]{0f, 0.52f, 1f}, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, bgPaint);

            // 2. Softly blurred latest-save artwork with 1.12x Ken-Burns drift (no visible edges)
            if (artBitmap != null && !artBitmap.isRecycled() && artAlpha > 0.01f) {
                float scale = 1.12f;
                float dw = w * scale;
                float dh = h * scale;
                float ox = (float) Math.sin(driftPhase) * w * 0.018f;
                float oy = (float) Math.cos(driftPhase * 0.7f) * h * 0.014f;
                dstRect.set((w - dw) * 0.5f + ox, (h - dh) * 0.5f + oy,
                        (w + dw) * 0.5f + ox, (h + dh) * 0.5f + oy);
                artPaint.setAlpha(Math.round(artAlpha * 84f)); // Tasteful ~33% ambient luminance
                c.drawBitmap(artBitmap, null, dstRect, artPaint);

                // Contrast scrim so foreground cards and typography stay crisp
                scrimPaint.setShader(new LinearGradient(
                        0, 0, w, h,
                        new int[]{0xCC090B10, 0xA80C0F16, 0xD8090B10},
                        new float[]{0f, 0.45f, 1f}, Shader.TileMode.CLAMP));
                c.drawRect(0, 0, w, h, scrimPaint);
            }

            // 3. Per-tab breathing atmospheric radial glow
            int mood = currentMoodColor();
            float breathe = reducedMotion ? 1f : (0.90f + 0.10f * (float) Math.sin(driftPhase * 1.6f));
            float gx = w * 0.72f + (float) Math.sin(driftPhase * 0.8f) * w * 0.04f;
            float gy = h * 0.16f;
            float gr = Math.max(w, h) * 0.62f * breathe;
            glowPaint.setShader(new RadialGradient(gx, gy, Math.max(1f, gr),
                    mood, 0x00000000, Shader.TileMode.CLAMP));
            c.drawRect(0, 0, w, h, glowPaint);

            // 4. Drifting Skyrim snow & hearth ember particles
            if (!reducedMotion) {
                for (int i = 0; i < PARTICLE_COUNT; i++) {
                    float twinkle = 0.72f + 0.28f * (float) Math.sin(driftPhase * 3.1f + i * 1.7f);
                    int alpha = Math.min(255, Math.max(0, Math.round(pAlpha[i] * twinkle * 255f)));
                    particlePaint.setColor(pGold[i]
                            ? ((alpha << 24) | 0x00DFBA6A)
                            : ((alpha << 24) | 0x00C8D6E8));
                    c.drawCircle(px[i] * w, py[i] * h, pr[i], particlePaint);
                }
            }
        }
    }

    /* ===================================================================== *
     * 2. Shared Spring-Gliding Rail Marker (DroidDeck ChipGlide)            *
     * ===================================================================== */

    static final class RailGlideView extends View {
        private final float d;
        private final boolean reducedMotion;
        private final Spring1D topSpring = new Spring1D(430f, 34f);
        private final Spring1D heightSpring = new Spring1D(430f, 34f);
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint barPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private View targetView;
        private long lastMs;
        private boolean animating;

        private final Runnable frame = new Runnable() {
            @Override public void run() {
                long now = SystemClock.uptimeMillis();
                float dt = Math.max(0.001f, (now - lastMs) / 1000f);
                lastMs = now;
                boolean m1 = topSpring.step(dt);
                boolean m2 = heightSpring.step(dt);
                invalidate();
                if (m1 || m2) {
                    postOnAnimation(this);
                } else {
                    animating = false;
                }
            }
        };

        RailGlideView(Context ctx, float density) {
            super(ctx);
            this.d = density;
            this.reducedMotion = isReducedMotion(ctx);
            setFocusable(false);
            setClickable(false);
            barPaint.setColor(Se64SkyrimTheme.TEXT_GOLD);
            linePaint.setColor(0x44C5A45A);
            linePaint.setStrokeWidth(Math.max(1f, d));
        }

        void moveTo(View item, boolean animate) {
            targetView = item;
            if (item == null) return;
            syncTarget(animate && !reducedMotion);
        }

        void syncLayoutNow() {
            if (targetView != null) {
                syncTarget(false);
            }
        }

        private void syncTarget(boolean animate) {
            if (targetView == null || targetView.getHeight() <= 0) {
                post(() -> {
                    if (targetView != null && targetView.getHeight() > 0) syncTarget(false);
                });
                return;
            }
            float ty = targetView.getTop();
            float th = targetView.getHeight();
            topSpring.setTarget(ty, !animate);
            heightSpring.setTarget(th, !animate);
            invalidate();
            if (animate && !animating) {
                animating = true;
                lastMs = SystemClock.uptimeMillis();
                postOnAnimation(frame);
            }
        }

        @Override protected void onDraw(Canvas c) {
            if (!topSpring.initialized || heightSpring.value <= 1f) return;
            int w = getWidth();
            float y = topSpring.value;
            float h = heightSpring.value;
            float bot = y + h;

            // Warm gold-to-transparent sweep across the active rail row
            fillPaint.setShader(new LinearGradient(
                    0, y, w, y,
                    new int[]{0x42C5A45A, 0x16C5A45A, 0x00C5A45A},
                    new float[]{0f, 0.58f, 1f}, Shader.TileMode.CLAMP));
            c.drawRect(0, y, w, bot, fillPaint);

            // Soft left-edge halo
            glowPaint.setShader(new RadialGradient(
                    3f * d, y + h * 0.5f, Math.max(1f, h * 0.9f),
                    0x44E2C478, 0x00E2C478, Shader.TileMode.CLAMP));
            c.drawRect(0, y, Math.min(w, h), bot, glowPaint);

            // Crisp top & bottom subtle rules
            c.drawLine(0, y, w * 0.85f, y, linePaint);
            c.drawLine(0, bot, w * 0.85f, bot, linePaint);

            // Left gold accent bar + center diamond notch
            c.drawRect(0, y, 3.2f * d, bot, barPaint);
            Se64SkyrimTheme.drawDiamond(c, 5.5f * d, y + h * 0.5f, 2.7f * d, barPaint);
        }
    }

    /* ===================================================================== *
     * 3. 4-Edge Elastic Controller Focus Frame (DroidDeck FocusGlide)       *
     * ===================================================================== */

    static final class FocusGlideOverlay extends View {
        private final float d;
        private final boolean reducedMotion;
        private final Spring1D sLeft = new Spring1D(460f, 34f);
        private final Spring1D sTop = new Spring1D(460f, 34f);
        private final Spring1D sRight = new Spring1D(460f, 34f);
        private final Spring1D sBottom = new Spring1D(460f, 34f);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint gemPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final int[] myLoc = new int[2];
        private final int[] targetLoc = new int[2];

        private View focusedView;
        private boolean controllerMode = false;
        private boolean suppressed = false;
        private float visibleAlpha = 0f;
        private long lastMs;
        private boolean animating;

        private final Runnable frame = new Runnable() {
            @Override public void run() {
                long now = SystemClock.uptimeMillis();
                float dt = Math.max(0.001f, (now - lastMs) / 1000f);
                lastMs = now;

                // Keep tracking scroll/layout shifts while active
                if (focusedView != null && focusedView.isAttachedToWindow() && focusedView.isShown()) {
                    updateTargetsFromFocused(false);
                }

                boolean moving = false;
                moving |= sLeft.step(dt);
                moving |= sTop.step(dt);
                moving |= sRight.step(dt);
                moving |= sBottom.step(dt);

                float targetA = (controllerMode && !suppressed && focusedView != null
                        && focusedView.isShown()) ? 1f : 0f;
                if (Math.abs(visibleAlpha - targetA) > 0.02f) {
                    visibleAlpha += (targetA - visibleAlpha) * Math.min(1f, dt * 14f);
                    moving = true;
                } else {
                    visibleAlpha = targetA;
                }

                invalidate();
                if (moving) {
                    postOnAnimation(this);
                } else {
                    animating = false;
                }
            }
        };

        FocusGlideOverlay(Context ctx, float density) {
            super(ctx);
            this.d = density;
            this.reducedMotion = isReducedMotion(ctx);
            setFocusable(false);
            setClickable(false);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);

            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeWidth(2.0f * d);
            strokePaint.setColor(0xFFE8CA7A);

            glowPaint.setStyle(Paint.Style.STROKE);
            glowPaint.setStrokeWidth(5.5f * d);
            glowPaint.setColor(0x40E2C478);

            gemPaint.setStyle(Paint.Style.FILL);
            gemPaint.setColor(0xFFE8CA7A);
        }

        void setControllerMode(boolean enabled) {
            if (this.controllerMode == enabled) return;
            this.controllerMode = enabled;
            kick();
        }

        void setSuppressed(boolean sup) {
            if (this.suppressed == sup) return;
            this.suppressed = sup;
            kick();
        }

        void trackView(View v) {
            if (v == null || v.getWidth() <= 0 || v.getHeight() <= 0) {
                focusedView = v;
                return;
            }
            boolean first = (focusedView == null || !sLeft.initialized);
            focusedView = v;
            updateTargetsFromFocused(first || reducedMotion);
            kick();
        }

        private void updateTargetsFromFocused(boolean snap) {
            if (focusedView == null || !focusedView.isAttachedToWindow()) return;
            getLocationInWindow(myLoc);
            focusedView.getLocationInWindow(targetLoc);
            float pad = 2.0f * d;
            float l = targetLoc[0] - myLoc[0] - pad;
            float t = targetLoc[1] - myLoc[1] - pad;
            float r = l + focusedView.getWidth() + pad * 2f;
            float b = t + focusedView.getHeight() + pad * 2f;

            if (snap) {
                sLeft.snap(l);
                sTop.snap(t);
                sRight.snap(r);
                sBottom.snap(b);
                return;
            }
            // Classic DroidDeck 4-edge stretch: leading edge gets a subtle velocity boost
            float dx = l - sLeft.value;
            float dy = t - sTop.value;
            if (dx > 8f * d) sRight.velocity += 220f * d;
            else if (dx < -8f * d) sLeft.velocity -= 220f * d;
            if (dy > 8f * d) sBottom.velocity += 220f * d;
            else if (dy < -8f * d) sTop.velocity -= 220f * d;

            sLeft.setTarget(l, false);
            sTop.setTarget(t, false);
            sRight.setTarget(r, false);
            sBottom.setTarget(b, false);
        }

        private void kick() {
            if (!animating) {
                animating = true;
                lastMs = SystemClock.uptimeMillis();
                postOnAnimation(frame);
            } else {
                invalidate();
            }
        }

        @Override protected void onDraw(Canvas c) {
            if (visibleAlpha <= 0.01f || !sLeft.initialized) return;
            float l = Math.min(sLeft.value, sRight.value - 4f * d);
            float t = Math.min(sTop.value, sBottom.value - 4f * d);
            float r = Math.max(sRight.value, l + 4f * d);
            float b = Math.max(sBottom.value, t + 4f * d);
            rect.set(l, t, r, b);

            int glowA = Math.round(visibleAlpha * 72f);
            int strokeA = Math.round(visibleAlpha * 245f);
            glowPaint.setAlpha(glowA);
            strokePaint.setAlpha(strokeA);
            gemPaint.setAlpha(strokeA);

            float rad = 4.5f * d;
            c.drawRoundRect(rect, rad, rad, glowPaint);
            c.drawRoundRect(rect, rad, rad, strokePaint);

            // Subtle corner diamonds like Skyrim's compass/menu reticle
            float g = 2.6f * d;
            Se64SkyrimTheme.drawDiamond(c, l, t, g, gemPaint);
            Se64SkyrimTheme.drawDiamond(c, r, t, g, gemPaint);
            Se64SkyrimTheme.drawDiamond(c, l, b, g, gemPaint);
            Se64SkyrimTheme.drawDiamond(c, r, b, g, gemPaint);
        }
    }

    /* ===================================================================== *
     * 4. Radial Gold-Obsidian Launch Flood (DroidDeck LaunchFlood)          *
     * ===================================================================== */

    static final class LaunchFloodOverlay extends View {
        private final float d;
        private final boolean reducedMotion;
        private final Paint floodPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float cx, cy, maxRadius, progress;
        private boolean active;
        private long startMs;
        private Runnable pendingCovered;
        private static final long DURATION_MS = 230L;

        private final Runnable tick = new Runnable() {
            @Override public void run() {
                if (!active) return;
                float t = Math.min(1f, (SystemClock.uptimeMillis() - startMs) / (float) DURATION_MS);
                // Cubic ease-in-out
                progress = t < 0.5f ? 4f * t * t * t : 1f - (float) Math.pow(-2f * t + 2f, 3) / 2f;
                invalidate();
                if (t < 1f) {
                    postOnAnimation(this);
                } else {
                    Runnable cb = pendingCovered;
                    pendingCovered = null;
                    if (cb != null) cb.run();
                }
            }
        };

        LaunchFloodOverlay(Context ctx, float density) {
            super(ctx);
            this.d = density;
            this.reducedMotion = isReducedMotion(ctx);
            setVisibility(GONE);
            setFocusable(false);
            setClickable(false);
            floodPaint.setColor(0xFF07090D);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(3.0f * d);
            ringPaint.setColor(0xFFE8CA7A);
        }

        boolean isBusy() {
            return active;
        }

        void launchFrom(View origin, Runnable onCovered) {
            if (active) return;
            if (reducedMotion || getWidth() <= 0 || getHeight() <= 0) {
                onCovered.run();
                return;
            }
            int[] myLoc = new int[2];
            int[] oLoc = new int[2];
            getLocationInWindow(myLoc);
            if (origin != null && origin.isAttachedToWindow()) {
                origin.getLocationInWindow(oLoc);
                cx = (oLoc[0] - myLoc[0]) + origin.getWidth() * 0.5f;
                cy = (oLoc[1] - myLoc[1]) + origin.getHeight() * 0.5f;
            } else {
                cx = getWidth() * 0.5f;
                cy = getHeight() * 0.5f;
            }
            float dx = Math.max(cx, getWidth() - cx);
            float dy = Math.max(cy, getHeight() - cy);
            maxRadius = (float) Math.hypot(dx, dy) * 1.05f;
            progress = 0f;
            active = true;
            pendingCovered = onCovered;
            startMs = SystemClock.uptimeMillis();
            setVisibility(VISIBLE);
            postOnAnimation(tick);
        }

        void reset() {
            active = false;
            pendingCovered = null;
            removeCallbacks(tick);
            progress = 0f;
            setVisibility(GONE);
        }

        @Override protected void onDraw(Canvas c) {
            if (!active) return;
            float r = maxRadius * progress;
            c.drawCircle(cx, cy, r, floodPaint);
            int ringA = Math.round((1f - progress * 0.65f) * 230f);
            ringPaint.setAlpha(ringA);
            c.drawCircle(cx, cy, Math.max(2f, r), ringPaint);
        }
    }

    /* ===================================================================== *
     * 5. Dynamic Console / Touch Action Prompt Bar                          *
     * ===================================================================== */

    static final class ConsoleActionBar extends LinearLayout {
        private final float d;
        private final boolean de;
        private boolean controllerMode;
        private int activeTab;

        ConsoleActionBar(Context ctx, float density, boolean german) {
            super(ctx);
            this.d = density;
            this.de = german;
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
            setPadding(Se64SkyrimTheme.dp(d, 10), Se64SkyrimTheme.dp(d, 4),
                    Se64SkyrimTheme.dp(d, 10), Se64SkyrimTheme.dp(d, 4));
            setBackgroundColor(0x99090C12);
            rebuild();
        }

        void update(boolean controller, int tab) {
            if (this.controllerMode == controller && this.activeTab == tab && getChildCount() > 0) return;
            this.controllerMode = controller;
            this.activeTab = tab;
            rebuild();
        }

        private void rebuild() {
            removeAllViews();
            if (controllerMode) {
                addPrompt("A", getContext().getString(R.string.se64_ui_select), Se64SkyrimTheme.TEXT_GOLD);
                if (activeTab != 0) {
                    addPrompt("B", getContext().getString(R.string.se64_ui_home), 0xFFBCC4D0);
                }
                addPrompt("L1/R1", getContext().getString(R.string.se64_ui_tabs), 0xFFBCC4D0);
                addPrompt("X", getContext().getString(R.string.se64_options), 0xFFBCC4D0);
                addPrompt("Y", getContext().getString(R.string.se64_mods), 0xFFBCC4D0);
                addPrompt("START", getContext().getString(R.string.se64_play), Se64SkyrimTheme.TEXT_GOLD);
            } else {
                addHintText(getContext().getString(R.string.se64_ui_hint));
            }
        }

        private void addPrompt(String glyph, String label, int glyphColor) {
            TextView pill = new TextView(getContext());
            pill.setText(glyph);
            pill.setTextColor(glyphColor);
            pill.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            pill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            pill.setPadding(Se64SkyrimTheme.dp(d, 6), Se64SkyrimTheme.dp(d, 1),
                    Se64SkyrimTheme.dp(d, 6), Se64SkyrimTheme.dp(d, 1));
            pill.setBackground(Se64SkyrimTheme.panelBg(d, 0xFF191E28,
                    (glyphColor & 0x00FFFFFF) | 0x88000000, false));
            LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            if (getChildCount() > 0) plp.leftMargin = Se64SkyrimTheme.dp(d, 12);
            addView(pill, plp);

            TextView tv = new TextView(getContext());
            tv.setText(label);
            tv.setTextColor(0xFF9EA6B3);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f);
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT);
            tlp.leftMargin = Se64SkyrimTheme.dp(d, 5);
            addView(tv, tlp);
        }

        private void addHintText(String msg) {
            TextView tv = new TextView(getContext());
            tv.setText(msg);
            tv.setTextColor(0xFF7D8594);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
            addView(tv);
        }
    }
}
