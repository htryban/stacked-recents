package com.trydent.stackedrecents;

import android.animation.AnimatorSet;
import android.app.ActivityManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.text.TextPaint;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.TextView;
import java.util.List;
import java.util.HashSet;
import android.util.SparseBooleanArray;
import android.os.Handler;
import android.os.Looper;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * OnePlus-style stacked Overview for the Moto launcher (Launcher3 QuickStep), phone layout only (the
 * cover screen; the tablet layout on the inner screen, which has its own list/grid switch, is left
 * alone).
 *
 * <ul>
 *   <li>Cards are laid out closer together: RecentsView's page spacing is made negative so that the
 *       newer card to the right of the front card overlaps it a little. Everything in the launcher
 *       that positions cards (layout, snapping, dismiss, the clear-all button) follows page
 *       spacing, so it stays consistent. The clear-all button keeps the stock gap.</li>
 *   <li>Cards left of the front card (older apps) are pulled in behind it, each one less than the
 *       one before, and shrink a little: an extra translation/scale term is added to TaskView's own
 *       applyTranslationX/applyScale, recomputed from the scroll position on every scroll frame.
 *       Cards right of the front card are untouched, so the live tile of the app you came from
 *       (always the newest card, so never left of the front card) still lines up.</li>
 *   <li>Newer cards are drawn above older ones (custom child drawing order). Touches follow the
 *       drawing order, and the swipe-to-dismiss target lookup (which walks cards by index) is
 *       corrected so it picks the card that is on top.</li>
 *   <li>Opening Overview from an app puts the previous app in front.</li>
 *   <li>Optionally smaller cards: the task rect from BaseContainerInterface.calculateTaskSize is
 *       scaled, keeping its bottom edge (default off, scale 1).</li>
 * </ul>
 */
final class StackHooks {
    static final String ACTION_SET = "com.trydent.stackedrecents.SET";
    /** How fast the cards behind converge: each one shows this fraction of the previous one's strip. */
    private static final float PEEK_DECAY = 0.2f;
    private static final float SHRINK_DECAY = 0.6f;

    private final XposedInterface xp;
    private final ClassLoader cl;
    private final Settings settings = new Settings();

    private Class<?> recentsViewCls, taskViewCls;
    private Field fIsTablet, fContainer, fTaskWidth, fInsets, fClearAll, fPageSpacing, fDismissTx, fFullscreen;
    /** The launcher's RecentsView, for the live app window's position (TaskViewSimulator has no link to it). */
    private volatile java.lang.ref.WeakReference<ViewGroup> mainRv;
    private Method mGetDeviceProfile, mSetDrawingOrderEnabled, mIsEventOverView, mSetInsets,
            mApplyTx, mApplyScale, mRunningIndex, mTaskCount, mSnapToPage, mGetNextPage;
    private Object overviewState, modalState, backgroundState;
    private Class<?> iconViewCls;
    private Method mGetIconView, mGetFirstTask, mLookupContext;
    private Field fTaskTitle, fTaskKey;
    private Method mKeyPackage, mIconGetDrawable;
    private final Map<String, String> labels = new java.util.HashMap<>();
    /** TaskView -> how much its app name shows (1 when it is the front card). */
    private final Map<View, Float> labelAlpha = new WeakHashMap<>();
    private Paint labelPaint;

    /** RecentsView -> the stock page spacing it asked for. */
    private final Map<View, Integer> stockSpacing = Collections.synchronizedMap(new WeakHashMap<>());
    /** TaskView -> {extra translationX, extra scale}. */
    private final Map<View, float[]> extra = new WeakHashMap<>();
    /** RecentsView -> last completed launcher state. */
    private final Map<View, Object> lastState = new WeakHashMap<>();
    private final Set<View> views = Collections.newSetFromMap(new WeakHashMap<>());
    private final ThreadLocal<Boolean> inHitTest = new ThreadLocal<>();
    private boolean receiverRegistered;
    private static final int SLIDE_MS = 300;
    private static final int FALLBACK_SLIDE_MS = 180;
    /** RecentsView -> the page it is sliding away from to show the previous app. */
    private final Map<View, Integer> pendingFrom = new WeakHashMap<>();
    private Method mSnapToPageDuration, mPageInTransition;
    private volatile boolean fromApp;
    private Field fActionsView;
    /** RecentsView -> its RAM refresh loop, while one runs. */
    private final Map<View, Runnable> ramLoops = new WeakHashMap<>();
    private static final long RAM_REFRESH_MS = 2000;

    StackHooks(XposedInterface xp, ClassLoader cl) {
        this.xp = xp;
        this.cl = cl;
    }

    void install() throws Throwable {
        recentsViewCls = cl.loadClass("com.android.quickstep.views.RecentsView");
        taskViewCls = cl.loadClass("com.android.quickstep.views.TaskView");
        Class<?> launcherRecents = cl.loadClass("com.android.quickstep.views.LauncherRecentsView");
        Class<?> pagedView = cl.loadClass("com.android.launcher3.PagedView");
        Class<?> dpCls = cl.loadClass("com.android.launcher3.DeviceProfile");
        Class<?> containerIface = cl.loadClass("com.android.quickstep.BaseContainerInterface");
        Class<?> orientation = cl.loadClass("com.android.quickstep.orientation.RecentsPagedOrientationHandler");
        Class<?> activityContext = cl.loadClass("com.android.launcher3.views.ActivityContext");
        Class<?> dragLayer = cl.loadClass("com.android.launcher3.views.BaseDragLayer");
        Class<?> launcherState = cl.loadClass("com.android.launcher3.LauncherState");

        fIsTablet = Refl.field(dpCls, "isTablet");
        fContainer = Refl.field(recentsViewCls, "mContainer");
        fTaskWidth = Refl.field(recentsViewCls, "mTaskWidth");
        fDismissTx = Refl.field(taskViewCls, "mDismissTranslationX");
        fFullscreen = Refl.field(recentsViewCls, "mFullscreenProgress");
        fInsets = Refl.field(pagedView, "mInsets");
        fClearAll = Refl.field(recentsViewCls, "mClearAllButton");
        fPageSpacing = Refl.field(pagedView, "mPageSpacing");
        fActionsView = Refl.field(recentsViewCls, "mActionsView");
        mGetDeviceProfile = activityContext.getMethod("getDeviceProfile");
        mSetDrawingOrderEnabled = Refl.method(ViewGroup.class, "setChildrenDrawingOrderEnabled", boolean.class);
        mIsEventOverView = dragLayer.getMethod("isEventOverView", View.class, MotionEvent.class);
        mSetInsets = recentsViewCls.getMethod("setInsets", Rect.class);
        mApplyTx = Refl.method(taskViewCls, "applyTranslationX");
        mApplyScale = Refl.method(taskViewCls, "applyScale");
        mRunningIndex = Refl.method(recentsViewCls, "getRunningTaskIndex");
        mTaskCount = Refl.method(recentsViewCls, "getTaskViewCount");
        mSnapToPage = Refl.method(pagedView, "snapToPage", int.class);
        mGetNextPage = Refl.method(pagedView, "getNextPage");
        mSnapToPageDuration = Refl.method(pagedView, "snapToPage", int.class, int.class);
        mPageInTransition = Refl.method(pagedView, "isPageInTransition");
        overviewState = Refl.field(launcherState, "OVERVIEW").get(null);
        modalState = Refl.field(launcherState, "OVERVIEW_MODAL_TASK").get(null);
        backgroundState = Refl.field(launcherState, "BACKGROUND_APP").get(null);

        installHeaderHooks(activityContext);
        installPairIcons();
        installLockSwap();
        installDismissPolish();

        // Optional smaller cards.
        Method calc = containerIface.getDeclaredMethod("calculateTaskSize", Context.class, dpCls, Rect.class,
                orientation, boolean.class);
        xp.hook(calc).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            Context ctx = (Context) chain.getArg(0);
            settings.load(ctx);
            if (!settings.enabled || settings.scale >= 1f || (Boolean) fIsTablet.get(chain.getArg(1))) return result;
            Rect r = (Rect) chain.getArg(2);
            if (r.isEmpty()) return result;
            float s = settings.scale;
            int w = Math.round(r.width() * s), h = Math.round(r.height() * s);
            // Keep the bottom edge (stock gap to the actions row, near the thumb), centre horizontally.
            int cx = r.centerX(), bottom = r.bottom;
            r.set(cx - w / 2, bottom - h, cx - w / 2 + w, bottom);
            return result;
        });

        // Closer cards: negative page spacing for RecentsView.
        xp.hook(pagedView.getDeclaredMethod("setPageSpacing", int.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            View v = (View) chain.getThisObject();
            if (!recentsViewCls.isInstance(v)) return chain.proceed();
            int stock = (Integer) chain.getArg(0);
            stockSpacing.put(v, stock);
            attach(v);
            return chain.proceed(new Object[]{spacingFor(v, stock)});
        });

        // setInsets sets the spacing before the task size is known; re-apply once it is.
        xp.hook(Refl.method(recentsViewCls, "updateSizeAndPadding"))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            View v = (View) chain.getThisObject();
            Integer stock = stockSpacing.get(v);
            if (stock != null) {
                int want = spacingFor(v, stock);
                if (fPageSpacing.getInt(v) != want) {
                    fPageSpacing.setInt(v, want);
                    v.requestLayout();
                }
            }
            return result;
        });

        // Keep the stock gap before the clear-all button.
        xp.hook(Refl.method(recentsViewCls, "getChildGap", int.class, int.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            int gap = (Integer) chain.proceed();
            View v = (View) chain.getThisObject();
            Integer stock = stockSpacing.get(v);
            if (stock == null) return gap;
            int clearAll = ((ViewGroup) v).indexOfChild((View) fClearAll.get(v));
            int a = (Integer) chain.getArg(0), b = (Integer) chain.getArg(1);
            if (clearAll < 0 || (a != clearAll && b != clearAll)) return gap;
            return gap + stock - fPageSpacing.getInt(v);
        });

        // Extra translation/scale terms on top of TaskView's own.
        xp.hook(mApplyTx).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            View tv = (View) chain.getThisObject();
            float[] e = extra.get(tv);
            if (e != null && e[0] != 0f) tv.setTranslationX(tv.getTranslationX() + e[0]);
            return result;
        });
        xp.hook(mApplyScale).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            View tv = (View) chain.getThisObject();
            float[] e = extra.get(tv);
            if (e != null && e[1] != 1f) {
                tv.setScaleX(tv.getScaleX() * e[1]);
                tv.setScaleY(tv.getScaleY() * e[1]);
            }
            return result;
        });

        // Recompute the stack on every scroll frame and layout.
        xp.hook(recentsViewCls.getDeclaredMethod("updateCurveProperties"))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            updateStack((ViewGroup) chain.getThisObject());
            return result;
        });
        xp.hook(pagedView.getDeclaredMethod("onLayout", boolean.class, int.class, int.class, int.class, int.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            if (recentsViewCls.isInstance(self)) updateStack((ViewGroup) self);
            return result;
        });

        // While the cards are (nearly) full screen -- quick switch along the gesture pill, the start of
        // a swipe up, a launch -- spread them out to the stock spacing, so the app being left slides
        // fully off screen instead of staying on the edge until the new app covers it. They gather
        // into the stack as fullscreen progress goes to 0 (Overview).
        xp.hook(recentsViewCls.getDeclaredMethod("setFullscreenProgress", float.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            updateStack((ViewGroup) chain.getThisObject());
            return result;
        });
        // The live app window follows the running card through TaskViewSimulator.setScroll(scroll
        // offset of the running card); add the same extra translation the card gets.
        xp.hook(cl.loadClass("com.android.quickstep.util.TaskViewSimulator").getDeclaredMethod("setScroll", float.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            java.lang.ref.WeakReference<ViewGroup> ref = mainRv;
            ViewGroup rv = ref == null ? null : ref.get();
            if (rv == null || !active(rv)) return chain.proceed();
            float offset = (Float) chain.getArg(0);
            return chain.proceed(new Object[]{offset + extraTx(rv, offset)});
        });

        // Clear-all fade (and the action buttons, which fade the other way) is computed from page
        // spacing, which is negative here: use the stock spacing for it, or the buttons stay hidden.
        xp.hook(Refl.method(cl.loadClass("com.android.quickstep.views.ClearAllButton"), "onRecentsViewScroll",
                int.class, boolean.class)).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            View cab = (View) chain.getThisObject();
            View rv = cab.getParent() instanceof View ? (View) cab.getParent() : null;
            Integer stock = rv == null ? null : stockSpacing.get(rv);
            if (stock == null || !recentsViewCls.isInstance(rv)) return chain.proceed();
            int cur = fPageSpacing.getInt(rv);
            if (cur == stock) return chain.proceed();
            fPageSpacing.setInt(rv, stock);
            try {
                return chain.proceed();
            } finally {
                fPageSpacing.setInt(rv, cur);
            }
        });

        // Newer cards on top.
        xp.hook(ViewGroup.class.getDeclaredMethod("getChildDrawingOrder", int.class, int.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object self = chain.getThisObject();
            if (!recentsViewCls.isInstance(self)) return chain.proceed();
            ViewGroup rv = (ViewGroup) self;
            int count = (Integer) chain.getArg(0), pos = (Integer) chain.getArg(1);
            if (!active(rv)) return pos;
            return computeOrder(rv, count)[pos];
        });

        // Swipe-to-dismiss picks the first card (by index) under the finger; make it skip cards
        // that are covered at that point by a card drawn above them.
        xp.hook(mIsEventOverView).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            if (inHitTest.get() != null || !Boolean.TRUE.equals(result)) return result;
            View view = (View) chain.getArg(0);
            if (!taskViewCls.isInstance(view) || !(view.getParent() instanceof ViewGroup)) return result;
            ViewGroup rv = (ViewGroup) view.getParent();
            if (!recentsViewCls.isInstance(rv) || !active(rv)) return result;
            int[] order = computeOrder(rv, rv.getChildCount());
            int self = rv.indexOfChild(view);
            boolean above = false;
            inHitTest.set(Boolean.TRUE);
            try {
                for (int idx : order) {
                    if (idx == self) {
                        above = true;
                        continue;
                    }
                    if (!above) continue;
                    View other = rv.getChildAt(idx);
                    if (!taskViewCls.isInstance(other) || other.getVisibility() != View.VISIBLE
                            || other.getAlpha() <= 0f) continue;
                    if (Boolean.TRUE.equals(mIsEventOverView.invoke(chain.getThisObject(), other, chain.getArg(1)))) {
                        return Boolean.FALSE;
                    }
                }
            } finally {
                inHitTest.remove();
            }
            return result;
        });

        // Remember whether Overview is being opened from an app or from the home screen.
        xp.hook(launcherRecents.getDeclaredMethod("onStateTransitionStart", launcherState))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            View rv = (View) chain.getThisObject();
            if (chain.getArg(0) == overviewState && lastState.get(rv) != overviewState && lastState.get(rv) != modalState) {
                fromApp = cameFromApp(rv);
            }
            Object result = chain.proceed();
            if (chain.getArg(0) == overviewState) startRam(rv);
            return result;
        });

        // Opened from an app: put the previous app in front. The slide runs together with the
        // launcher's "app shrinks into its card" animation (gesture end / recents key), so the app
        // lands on the right while the previous app comes to the centre.
        Class<?> endTargetCls = cl.loadClass("com.android.quickstep.GestureState$GestureEndTarget");
        Class<?> tvsArr = java.lang.reflect.Array.newInstance(
                cl.loadClass("com.android.quickstep.util.TaskViewSimulator"), 0).getClass();
        xp.hook(recentsViewCls.getDeclaredMethod("onPrepareGestureEndAnimation", AnimatorSet.class, endTargetCls, tvsArr))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            View rv = (View) chain.getThisObject();
            Object target = chain.getArg(1);
            if (target == null || !"RECENTS".equals(((Enum<?>) target).name())) return result;
            boolean came = cameFromApp(rv);
            if (!settings.focusPrevious || !active(rv) || !came) return result;
            int from = Math.max(0, (Integer) mRunningIndex.invoke(rv));
            if (from + 1 >= (Integer) mTaskCount.invoke(rv) || (Integer) mGetNextPage.invoke(rv) != from) return result;
            AnimatorSet anim = (AnimatorSet) chain.getArg(0);
            long total = anim == null ? -1 : anim.getTotalDuration();
            int duration = (int) (total > 0 ? Math.max(200, Math.min(400, total)) : SLIDE_MS);
            pendingFrom.put(rv, from);
            mSnapToPageDuration.invoke(rv, from + 1, duration);
            return result;
        });

        // While that slide is pending, the launcher re-applies the old page when the gesture ends
        // (setCurrentPage(old)), which would jump back: keep the new page instead.
        xp.hook(pagedView.getDeclaredMethod("setCurrentPage", int.class, int.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object self = chain.getThisObject();
            Integer from = recentsViewCls.isInstance(self) ? pendingFrom.get(self) : null;
            if (from != null && (Integer) chain.getArg(0) == from) {
                if ((Boolean) mPageInTransition.invoke(self)) return null; // let the slide finish
                return chain.proceed(new Object[]{from + 1, chain.getArg(1)});
            }
            return chain.proceed();
        });

        xp.hook(launcherRecents.getDeclaredMethod("onStateTransitionComplete", launcherState))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            View rv = (View) chain.getThisObject();
            Object state = chain.getArg(0);
            Object prev = lastState.put(rv, state);
            if (state != overviewState) {
                pendingFrom.remove(rv);
                return result;
            }
            if (prev == overviewState || prev == modalState) return result;
            // Fallback (no gesture-end animation was seen): a quick slide right after.
            if (pendingFrom.containsKey(rv) || !fromApp || !settings.focusPrevious || !active(rv)) {
                rv.postDelayed(() -> pendingFrom.remove(rv), 600);
                return result;
            }
            int from = Math.max(0, (Integer) mRunningIndex.invoke(rv));
            rv.post(() -> {
                try {
                    if (from + 1 < (Integer) mTaskCount.invoke(rv) && (Integer) mGetNextPage.invoke(rv) == from) {
                        mSnapToPageDuration.invoke(rv, from + 1, FALLBACK_SLIDE_MS);
                    }
                } catch (ReflectiveOperationException e) {
                    Hook.log("focus previous", e);
                }
            });
            return result;
        });
    }

    // ---- Lock <-> App info swap ----

    /** Our "Lock"/"Unlock" menu entries (PinSystemShortcut instances) -> their card. */
    private final Map<Object, View> lockEntries = new WeakHashMap<>();
    private Method mLockApp, mGetLockState, mGetTaskContainers, mContainerFromContext, mCurrentPageTaskView,
            mSetNeedFinish, mDismissMenu, mFactoryShortcuts;
    private java.lang.reflect.Constructor<?> pinCtor;
    private Class<?> appInfoCls;
    private Object lockUnlocked, lockLocked, appInfoFactory;
    private Field fActionsLock;

    private boolean swapActive(View v) {
        return settings.enabled && settings.swapLock && phoneHeader(v);
    }

    /**
     * The actions bar's lock button opens App info for the front card instead, and the card menu's
     * "App info" entry becomes "Lock"/"Unlock" (the same lock the button toggled). Phone layout only.
     */
    private void installLockSwap() throws Throwable {
        Class<?> actionsCls = cl.loadClass("com.android.quickstep.views.OverviewActionsView");
        Class<?> lockStateCls = cl.loadClass("com.android.quickstep.views.TaskView$LockState");
        Class<?> overlayFactory = cl.loadClass("com.android.quickstep.TaskOverlayFactory");
        Class<?> shortcut = cl.loadClass("com.android.launcher3.popup.SystemShortcut");
        Class<?> pin = cl.loadClass("com.android.quickstep.TaskShortcutFactory$PinSystemShortcut");
        Class<?> containerIface = cl.loadClass("com.android.quickstep.views.RecentsViewContainer");
        Class<?> taskContainer = cl.loadClass("com.android.quickstep.views.TaskView$TaskContainer");
        Class<?> factoryIface = cl.loadClass("com.android.quickstep.TaskShortcutFactory");
        appInfoCls = cl.loadClass("com.android.launcher3.popup.SystemShortcut$AppInfo");
        lockUnlocked = Refl.field(lockStateCls, "UNLOCKED").get(null);
        lockLocked = Refl.field(lockStateCls, "LOCKED").get(null);
        appInfoFactory = Refl.field(factoryIface, "APP_INFO").get(null);
        mFactoryShortcuts = factoryIface.getMethod("getShortcuts", containerIface, taskContainer);
        mLockApp = Refl.method(recentsViewCls, "lockApp", String.class,
                lockStateCls, cl.loadClass("com.android.systemui.shared.recents.model.Task$TaskKey"), taskViewCls);
        mGetLockState = Refl.method(taskViewCls, "getLockState");
        mGetTaskContainers = Refl.method(taskViewCls, "getTaskContainers");
        mContainerFromContext = Refl.method(containerIface, "containerFromContext", Context.class);
        mCurrentPageTaskView = Refl.method(recentsViewCls, "getCurrentPageTaskView");
        mSetNeedFinish = Refl.method(shortcut, "setNeedFinishRecentTransition", boolean.class);
        mDismissMenu = Refl.method(shortcut, "dismissTaskMenuView");
        pinCtor = pin.getDeclaredConstructor(containerIface, taskContainer);
        pinCtor.setAccessible(true);
        fActionsLock = Refl.field(actionsCls, "mLock");

        // Bottom button: App info.
        xp.hook(actionsCls.getDeclaredMethod("onClick", View.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            View actions = (View) chain.getThisObject();
            View clicked = (View) chain.getArg(0);
            if (clicked != fActionsLock.get(actions) || !swapActive(actions)) return chain.proceed();
            View rv = recentsOf(actions);
            View tv = rv == null ? null : (View) mCurrentPageTaskView.invoke(rv);
            if (tv == null) return null;
            openAppInfo(tv, clicked);
            return null;
        });
        Method updateLockState = Refl.method(actionsCls, "updateLockState", lockStateCls, taskViewCls);
        xp.hook(updateLockState).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            View actions = (View) chain.getThisObject();
            if (!swapActive(actions)) return chain.proceed();
            Object result = chain.proceed(new Object[]{lockUnlocked, chain.getArg(1)}); // plain button background
            styleInfoButton((ImageButton) fActionsLock.get(actions));
            return result;
        });
        xp.hook(Refl.method(actionsCls, "updateLockButtonEnabledState", Context.class,
                cl.loadClass("com.android.systemui.shared.recents.model.Task")))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            View actions = (View) chain.getThisObject();
            if (swapActive(actions)) ((View) fActionsLock.get(actions)).setEnabled(true);
            return result;
        });

        // Card menu: App info -> Lock / Unlock.
        xp.hook(Refl.methodByArity(overlayFactory, "getEnabledShortcuts", 3))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            View tv = (View) chain.getArg(0);
            if (!(result instanceof List) || tv.getClass() != taskViewCls || !swapActive(tv)) return result;
            @SuppressWarnings("unchecked")
            List<Object> list = (List<Object>) result;
            for (int i = 0; i < list.size(); i++) {
                if (!appInfoCls.isInstance(list.get(i))) continue;
                Object rvc = mContainerFromContext.invoke(null, tv.getContext());
                Object entry = pinCtor.newInstance(rvc, chain.getArg(1));
                mSetNeedFinish.invoke(entry, false); // toggle in place, stay in Overview
                synchronized (lockEntries) {
                    lockEntries.put(entry, tv);
                }
                list.set(i, entry);
                break;
            }
            return result;
        });
        xp.hook(shortcut.getDeclaredMethod("setIconAndLabelFor", View.class, TextView.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            View tv = lockTarget(chain.getThisObject());
            if (tv == null) return chain.proceed();
            View icon = (View) chain.getArg(0);
            TextView label = (TextView) chain.getArg(1);
            boolean locked = mGetLockState.invoke(tv) != lockUnlocked;
            Drawable d = launcherDrawable(icon.getContext(), locked ? "lock_open" : "ic_menu_app_lock_lock");
            if (d != null) {
                d = d.mutate();
                if (icon.getBackgroundTintList() == null) d.setTint(label.getCurrentTextColor());
                icon.setBackground(d);
            }
            label.setText(locked ? "Unlock" : "Lock");
            return null;
        });
        try {
            xp.hook(shortcut.getDeclaredMethod("createAccessibilityAction", Context.class))
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                View tv = lockTarget(chain.getThisObject());
                if (tv == null) return chain.proceed();
                android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction a =
                        (android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction) chain.proceed();
                return new android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction(a.getId(),
                        mGetLockState.invoke(tv) != lockUnlocked ? "Unlock" : "Lock");
            });
        } catch (NoSuchMethodException ignored) {
        }
        xp.hook(pin.getDeclaredMethod("onClick", View.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object entry = chain.getThisObject();
            View tv = lockTarget(entry);
            if (tv == null) return chain.proceed();
            try {
                mDismissMenu.invoke(entry);
            } catch (Throwable e) {
                Hook.log("dismiss menu", e);
            }
            Object task = mGetFirstTask.invoke(tv);
            View rv = tv.getParent() instanceof View ? (View) tv.getParent() : null;
            if (task == null || rv == null || !recentsViewCls.isInstance(rv)) return null;
            Object key = fTaskKey.get(task);
            Object next = mGetLockState.invoke(tv) == lockLocked ? lockUnlocked : lockLocked;
            mLockApp.invoke(rv, (String) mKeyPackage.invoke(key), next, key, tv);
            Hook.log("lock " + mKeyPackage.invoke(key) + " -> " + next);
            tv.invalidate();
            return null;
        });
    }

    // ---- swipe-to-dismiss polish ----

    /**
     * Extra older cards (beyond the stock two) whose thumbnails/icons we keep loaded: the two the
     * stack shows, plus one more that moves into view when a card is dismissed.
     */
    private static final int EXTRA_LOADED = 3;
    private Field fKeyId, fHasVisibleData, fOverviewEnabled, fTaskListChangeId, fScroller;
    private Method mPageNearest, mContainerTask, mVisibilityChanged, mRunningTaskView;
    /** Task ids we loaded beyond the stock range, per RecentsView. */
    private final Map<View, Set<Integer>> extraLoaded = new WeakHashMap<>();

    private void installDismissPolish() throws Throwable {
        Class<?> containerCls = cl.loadClass("com.android.quickstep.views.TaskView$TaskContainer");
        Class<?> pagedView = cl.loadClass("com.android.launcher3.PagedView");
        fKeyId = Refl.field(cl.loadClass("com.android.systemui.shared.recents.model.Task$TaskKey"), "id");
        fHasVisibleData = Refl.field(recentsViewCls, "mHasVisibleTaskData");
        fOverviewEnabled = Refl.field(recentsViewCls, "mOverviewStateEnabled");
        fTaskListChangeId = Refl.field(recentsViewCls, "mTaskListChangeId");
        fScroller = Refl.field(pagedView, "mScroller");
        mPageNearest = Refl.method(pagedView, "getPageNearestToCenterOfScreen");
        mContainerTask = Refl.method(containerCls, "getTask");
        mVisibilityChanged = Refl.method(taskViewCls, "onTaskListVisibilityChanged", boolean.class, int.class);
        mRunningTaskView = Refl.method(recentsViewCls, "getRunningTaskView");

        // Dragging a card to dismiss it raises it (translationZ) above every card; in the stack it
        // should stay under the newer card on its right.
        xp.hook(Refl.methodByArity(recentsViewCls, "createTaskDismissAnimation", 6))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            View rv = (View) chain.getThisObject();
            View tv = (View) chain.getArg(1);
            if (active(rv) && tv != null && tv.getTranslationZ() != 0f) tv.setTranslationZ(0f);
            return result;
        });

        // Stock loads thumbnails for two cards each side of the centre, but the stack shows more
        // older cards than that: keep a couple more loaded so none pops in when a card moves up.
        xp.hook(Refl.method(recentsViewCls, "loadVisibleTaskData", int.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            ViewGroup rv = (ViewGroup) chain.getThisObject();
            if (!active(rv)) return chain.proceed();
            SparseBooleanArray loaded = (SparseBooleanArray) fHasVisibleData.get(rv);
            Set<Integer> prev = extraLoaded.get(rv);
            // Hide our extra entries from stock so it doesn't unload them on every call.
            Set<Integer> hidden = new HashSet<>();
            if (prev != null) {
                for (int id : prev) {
                    if (loaded.get(id)) {
                        loaded.delete(id);
                        hidden.add(id);
                    }
                }
            }
            Object result;
            try {
                result = chain.proceed();
            } catch (Throwable t) {
                for (int id : hidden) loaded.put(id, true);
                throw t;
            }
            int flags = (Integer) chain.getArg(0);
            Set<Integer> now = new HashSet<>();
            Object scroller = fScroller.get(rv);
            boolean go = (fOverviewEnabled.getBoolean(rv)
                    || !(Boolean) scroller.getClass().getMethod("isFinished").invoke(scroller))
                    && fTaskListChangeId.getInt(rv) != -1;
            if (go) {
                int nearest = (Integer) mPageNearest.invoke(rv);
                Object running = mRunningTaskView.invoke(rv);
                int count = rv.getChildCount();
                for (int i = nearest + 3; i <= nearest + 2 + EXTRA_LOADED && i < count; i++) {
                    View tv = rv.getChildAt(i);
                    if (!taskViewCls.isInstance(tv) || tv == running) continue;
                    boolean need = false;
                    for (Object c : (List<?>) mGetTaskContainers.invoke(tv)) {
                        Object task = c == null ? null : mContainerTask.invoke(c);
                        if (task == null) continue;
                        int id = fKeyId.getInt(fTaskKey.get(task));
                        if (loaded.get(id)) continue; // stock has it
                        now.add(id);
                        if (!hidden.contains(id)) need = true;
                        loaded.put(id, true);
                    }
                    if (need) mVisibilityChanged.invoke(tv, true, flags);
                }
            }
            // Unload the ones that left our range (and that stock didn't take over).
            for (int id : hidden) {
                if (now.contains(id) || loaded.get(id)) continue;
                View tv = taskViewById(rv, id);
                if (tv != null) mVisibilityChanged.invoke(tv, false, flags);
            }
            extraLoaded.put(rv, now);
            return result;
        });
    }

    private View taskViewById(ViewGroup rv, int id) throws ReflectiveOperationException {
        for (int i = 0; i < rv.getChildCount(); i++) {
            View tv = rv.getChildAt(i);
            if (!taskViewCls.isInstance(tv)) continue;
            for (Object c : (List<?>) mGetTaskContainers.invoke(tv)) {
                Object task = c == null ? null : mContainerTask.invoke(c);
                if (task != null && fKeyId.getInt(fTaskKey.get(task)) == id) return tv;
            }
        }
        return null;
    }

    private View lockTarget(Object shortcut) {
        synchronized (lockEntries) {
            return lockEntries.get(shortcut);
        }
    }

    private View recentsOf(View actions) {
        for (View v : views) {
            try {
                if (fActionsView.get(v) == actions) return v;
            } catch (IllegalAccessException ignored) {
            }
        }
        return null;
    }

    private static Drawable launcherDrawable(Context ctx, String name) {
        int id = ctx.getResources().getIdentifier(name, "drawable", ctx.getPackageName());
        return id == 0 ? null : ctx.getDrawable(id);
    }

    private static void styleInfoButton(ImageButton b) {
        Drawable d = launcherDrawable(b.getContext(), "ic_info_no_shadow");
        if (d != null) {
            d = d.mutate();
            d.setTint(Color.WHITE);
            b.setImageDrawable(d);
        }
        b.setContentDescription("App info");
    }

    private void openAppInfo(View tv, View source) throws Exception {
        List<?> containers = (List<?>) mGetTaskContainers.invoke(tv);
        if (containers != null && !containers.isEmpty()) {
            Object rvc = mContainerFromContext.invoke(null, tv.getContext());
            List<?> shortcuts = (List<?>) mFactoryShortcuts.invoke(appInfoFactory, rvc, containers.get(0));
            if (shortcuts != null && !shortcuts.isEmpty()) {
                ((View.OnClickListener) shortcuts.get(0)).onClick(source);
                return;
            }
        }
        // Fallback: plain Settings app-details screen.
        Object task = mGetFirstTask.invoke(tv);
        if (task == null) return;
        Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                android.net.Uri.fromParts("package", (String) mKeyPackage.invoke(fTaskKey.get(task)), null))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        tv.getContext().startActivity(i);
    }

    /**
     * OnePlus-style memory readout under the cards, in the stock actions bar's hint line (above
     * "Clear all"; Moto never fills that line). Refreshed while Overview is showing.
     */
    private void startRam(View rv) {
        if (ramLoops.containsKey(rv)) return;
        long start = android.os.SystemClock.uptimeMillis();
        Runnable loop = new Runnable() {
            @Override
            public void run() {
                TextView hint = ramView(rv);
                // Overview may not be on screen yet when its transition starts.
                boolean early = android.os.SystemClock.uptimeMillis() - start < 1500;
                boolean keep = hint != null && rv.isAttachedToWindow() && (early || rv.isShown());
                if (hint != null) {
                    if (!settings.enabled || !settings.ram || !active(rv)) {
                        if (hint.getText().length() > 0) hint.setText("");
                    } else {
                        hint.setText(ramText(rv.getContext()));
                    }
                }
                if (keep) rv.postDelayed(this, early ? 500 : RAM_REFRESH_MS);
                else ramLoops.remove(rv);
            }
        };
        ramLoops.put(rv, loop);
        rv.post(loop);
    }

    private TextView ramView(View rv) {
        try {
            View actions = (View) fActionsView.get(rv);
            if (actions == null) return null;
            int id = actions.getResources().getIdentifier("lock_hint", "id", actions.getContext().getPackageName());
            View v = id == 0 ? null : actions.findViewById(id);
            return v instanceof TextView ? (TextView) v : null;
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    private static final int[] NOMINAL_GB = {2, 3, 4, 6, 8, 10, 12, 16, 18, 20, 24, 32, 48, 64};

    static String ramText(Context ctx) {
        ActivityManager am = ctx.getSystemService(ActivityManager.class);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        double gb = 1000.0 * 1000 * 1000;
        int total = (int) Math.ceil(mi.totalMem / gb);
        for (int n : NOMINAL_GB) {
            if (n >= mi.totalMem / gb) {
                total = n;
                break;
            }
        }
        return String.format(java.util.Locale.getDefault(), "%.1f GB available | %d GB", mi.availMem / gb, total);
    }

    /**
     * From an app: the launcher is in its "background app" state, which it enters when an app
     * shrinks into Overview (swipe-up gesture or recents key). Opening Overview from the home
     * screen goes straight from the normal state.
     */
    private boolean cameFromApp(View rv) {
        return lastState.get(rv) == backgroundState;
    }

    /**
     * OnePlus-style card header on the phone layout: the app icon sits at the left edge of the card
     * (stock: centred), there is no chevron, and the front card shows its app name next to the
     * icon. The header is one wide touch target: tapping it on the front card opens the app menu,
     * on another card it scrolls that card to the front (stock behaviour of the icon). Split pairs
     * (GroupedTaskView, two icons) keep the stock header.
     */
    private void installHeaderHooks(Class<?> activityContext) throws Throwable {
        iconViewCls = cl.loadClass("com.android.quickstep.views.IconView");
        Class<?> taskCls = cl.loadClass("com.android.systemui.shared.recents.model.Task");
        mGetIconView = Refl.method(taskViewCls, "getIconView");
        mGetFirstTask = Refl.method(taskViewCls, "getFirstTask");
        fTaskTitle = Refl.field(taskCls, "title");
        fTaskKey = Refl.field(taskCls, "key");
        mKeyPackage = Refl.method(cl.loadClass("com.android.systemui.shared.recents.model.Task$TaskKey"), "getPackageName");
        mIconGetDrawable = Refl.method(iconViewCls, "getDrawable");
        mLookupContext = Refl.method(activityContext, "lookupContext", Context.class);
        Class<?> orientedState = cl.loadClass("com.android.quickstep.util.RecentsOrientedState");

        xp.hook(Refl.method(taskViewCls, "setIconOrientation", orientedState))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            View tv = (View) chain.getThisObject();
            if (tv.getClass() != taskViewCls || !phoneHeader(tv)) return result;
            View icon = (View) mGetIconView.invoke(tv);
            if (icon == null) return result;
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) icon.getLayoutParams();
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
            lp.leftMargin = 0;
            lp.rightMargin = 0;
            icon.setLayoutParams(lp);
            icon.setTranslationX(0f);
            return result;
        });

        xp.hook(iconViewCls.getDeclaredMethod("setArrowDrawable", Drawable.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            View icon = (View) chain.getThisObject();
            if (icon.getParent() instanceof View && headerCard((View) icon.getParent()) && phoneHeader(icon)) {
                return chain.proceed(new Object[]{null});
            }
            return chain.proceed();
        });

        xp.hook(iconViewCls.getDeclaredMethod("onDraw", Canvas.class))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            View icon = (View) chain.getThisObject();
            if (!(icon.getParent() instanceof View)) return result;
            View tv = (View) icon.getParent();
            if (!headerCard(tv)) return result;
            Float a = labelAlpha.get(tv);
            if (a == null || a <= 0f || !phoneHeader(icon)) return result;
            Drawable d = (Drawable) mIconGetDrawable.invoke(icon);
            if (d == null) return result;
            Rect bounds = d.getBounds();
            String title;
            if (tv.getClass() == taskViewCls) {
                Object task = mGetFirstTask.invoke(tv);
                title = task == null ? null : appLabel(icon.getContext(), task);
            } else {
                // Pair: only on the front icon, after the icons tucked in behind it.
                PairHeader h = icon == mGetIconView.invoke(tv) ? pairHeader(tv, icon, bounds) : null;
                if (h == null) return result;
                title = h.text;
                bounds = new Rect(bounds);
                bounds.right = h.iconsRight;
            }
            if (title == null || title.isEmpty()) return result;
            drawLabel((Canvas) chain.getArg(0), icon, bounds, title, a);
            return result;
        });
    }

    // ---- App pairs: icons at the card's left edge, stacked ----

    private static final float PAIR_DX = 0.55f, PAIR_DY = 0.14f;
    private static final String PAIR_SEPARATOR = " | ";
    private Class<?> groupedCls;
    private Method mSecondIcon, mThirdIcon, mDrawableWidth, mDelegateSetBounds, mIsLeftRight;
    /** Second icon of a stacked pair -> how far right of the front icon it sits (px). */
    private final Map<View, Integer> pairBackIcons = new WeakHashMap<>();
    /** Front icon of a pair -> where the last touch on the header began (px from its left edge). */
    private final Map<View, Float> pairTouchX = new WeakHashMap<>();

    /** What a pair's header shows, and which app each part of it belongs to. */
    private static final class PairHeader {
        String text;
        int iconsRight;
        /** ends[n]: right edge of header part n; owner[n]: the app (container index) it opens. */
        final List<Float> ends = new ArrayList<>();
        final List<Integer> owner = new ArrayList<>();

        void part(float end, int app) {
            ends.add(end);
            owner.add(app);
        }

        int appAt(float x) {
            for (int n = 0; n < ends.size(); n++) if (x < ends.get(n)) return owner.get(n);
            return owner.get(owner.size() - 1);
        }
    }

    /** Null when the pair's icons are not stacked (tablet layout, header off). */
    private PairHeader pairHeader(View tv, View front, Rect bounds) throws ReflectiveOperationException {
        Integer dx = pairBackIcons.get((View) mSecondIcon.invoke(tv));
        if (dx == null) return null;
        List<String> names = new ArrayList<>();
        List<Integer> apps = new ArrayList<>();
        List<?> containers = (List<?>) mGetTaskContainers.invoke(tv);
        PairHeader h = new PairHeader();
        for (int i = 0; i < containers.size(); i++) {
            Object task = mContainerTask.invoke(containers.get(i));
            String name = task == null ? null : appLabel(front.getContext(), task);
            if (name != null && !name.isEmpty()) {
                names.add(name);
                apps.add(i);
            }
            h.part(bounds.right + i * dx, i);
        }
        if (containers.isEmpty()) return null;
        h.iconsRight = bounds.right + dx * (containers.size() - 1);

        // Names that don't fit side by side are shortened to an equal share each, so that every
        // app keeps a name to tap.
        Paint paint = labelPaint(front);
        float gap = labelGap(front), sep = paint.measureText(PAIR_SEPARATOR);
        float room = front.getWidth() - h.iconsRight - 2 * gap;
        if (!names.isEmpty() && paint.measureText(TextUtils.join(PAIR_SEPARATOR, names)) > room) {
            float share = Math.max(0f, (room - sep * (names.size() - 1)) / names.size());
            for (int i = 0; i < names.size(); i++) {
                names.set(i, TextUtils.ellipsize(names.get(i), new TextPaint(paint), share,
                        TextUtils.TruncateAt.END).toString());
            }
        }
        float x = h.iconsRight + gap;
        for (int i = 0; i < names.size(); i++) {
            x += paint.measureText(names.get(i)) + sep;
            h.part(x - sep / 2f, apps.get(i));
        }
        h.text = TextUtils.join(PAIR_SEPARATOR, names);
        return h;
    }

    /** Cards that get the OnePlus header: plain tasks and app pairs (not desktop cards). */
    private boolean headerCard(View tv) {
        return tv.getClass() == taskViewCls || (groupedCls != null && groupedCls.isInstance(tv));
    }

    /**
     * App pair cards: stock centres one icon (with its menu arrow) over each app. Instead both go to
     * the card's left edge like a single app's icon, the second partly behind the first, to its right
     * and, when the apps are one above the other, lower (a third, in a three-app split, further on).
     * The front icon takes every tap on the header; the icon or name that was tapped decides whose
     * menu opens.
     */
    private void installPairIcons() throws Throwable {
        groupedCls = cl.loadClass("com.android.quickstep.views.GroupedTaskView");
        mSecondIcon = Refl.method(groupedCls, "getSecondaryIconView");
        mThirdIcon = Refl.method(groupedCls, "getThirdIconView");
        mIsLeftRight = Refl.method(groupedCls, "isLeftRight");
        mDrawableWidth = Refl.method(iconViewCls, "getDrawableWidth");
        mDelegateSetBounds = Refl.method(cl.loadClass("com.android.launcher3.util.TransformingTouchDelegate"),
                "setBounds", int.class, int.class, int.class, int.class);

        xp.hook(Refl.method(groupedCls, "updateIconPlacement"))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            View tv = (View) chain.getThisObject();
            View front = (View) mGetIconView.invoke(tv);
            View second = (View) mSecondIcon.invoke(tv);
            View third = (View) mThirdIcon.invoke(tv);
            if (front == null || second == null) return result;
            if (!phoneHeader(tv)) {
                if (pairBackIcons.remove(second) != null) {
                    front.setTranslationZ(0f);
                    second.setTranslationZ(0f);
                    if (third != null) third.setTranslationZ(0f);
                }
                return result;
            }
            int size = (Integer) mDrawableWidth.invoke(front);
            boolean sideBySide = Boolean.TRUE.equals(mIsLeftRight.invoke(tv));
            int dx = Math.round(size * PAIR_DX), dy = sideBySide ? 0 : Math.round(size * PAIR_DY);
            // Wide front icon, as for a single app: it draws the names and takes taps on the header.
            placePairIcon(front, ViewGroup.LayoutParams.MATCH_PARENT, 0, 0, 2f);
            placePairIcon(second, size, dx, dy, 1f);
            if (third != null && third.getVisibility() != View.GONE) placePairIcon(third, size, 2 * dx, 2 * dy, 0f);
            pairBackIcons.put(second, dx);
            front.setOnTouchListener((v, e) -> {
                if (e.getActionMasked() == MotionEvent.ACTION_DOWN) pairTouchX.put(v, e.getX());
                return false;
            });
            return result;
        });

        xp.hook(Refl.methodByArity(taskViewCls, "computeAndSetIconTouchDelegate", 3))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            View icon = (View) chain.getArg(0);
            // The front icon handles the whole header, so the second one gets no touch area.
            if (pairBackIcons.containsKey(icon) && phoneHeader(icon)) {
                mDelegateSetBounds.invoke(chain.getArg(2), 0, 0, 0, 0);
            }
            return result;
        });

        // Its callers may have it inlined, which would skip the hook.
        for (Method m : taskViewCls.getDeclaredMethods()) {
            if (m.getName().equals("showTaskMenu") || m.getName().startsWith("lambda$setIcon$")) xp.deoptimize(m);
        }
        xp.hook(Refl.methodByArity(taskViewCls, "showTaskMenuWithContainer", 1))
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            View icon = chain.getArg(0) instanceof View ? (View) chain.getArg(0) : null;
            Float x = icon == null ? null : pairTouchX.remove(icon);
            View tv = (View) chain.getThisObject();
            if (x == null || !groupedCls.isInstance(tv) || !phoneHeader(tv)) return chain.proceed();
            Drawable d = (Drawable) mIconGetDrawable.invoke(icon);
            PairHeader h = d == null ? null : pairHeader(tv, icon, d.getBounds());
            int app = h == null ? 0 : h.appAt(x);
            Object target = app == 1 ? mSecondIcon.invoke(tv) : app == 2 ? mThirdIcon.invoke(tv) : icon;
            return target == null ? chain.proceed() : chain.proceed(new Object[]{target});
        });
    }

    private static void placePairIcon(View icon, int width, int tx, int ty, float z) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) icon.getLayoutParams();
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.width = width;
        lp.leftMargin = 0;
        lp.rightMargin = 0;
        icon.setLayoutParams(lp);
        icon.setTranslationX(tx);
        icon.setTranslationY(ty);
        // Drawing order only (front icon on top): no shadow.
        if (icon.getOutlineProvider() != null) icon.setOutlineProvider(null);
        icon.setTranslationZ(z);
    }

    /** The task's title, or (Moto leaves it empty) the app's label. */
    private String appLabel(Context ctx, Object task) throws ReflectiveOperationException {
        String title = (String) fTaskTitle.get(task);
        if (title != null && !title.isEmpty()) return title;
        Object key = fTaskKey.get(task);
        String pkg = key == null ? null : (String) mKeyPackage.invoke(key);
        if (pkg == null) return null;
        String label = labels.get(pkg);
        if (label == null) {
            try {
                PackageManager pm = ctx.getPackageManager();
                label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString();
            } catch (PackageManager.NameNotFoundException e) {
                label = "";
            }
            labels.put(pkg, label);
        }
        return label;
    }

    private Paint labelPaint(View icon) {
        if (labelPaint == null) {
            DisplayMetrics dm = icon.getResources().getDisplayMetrics();
            labelPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            labelPaint.setColor(Color.WHITE);
            labelPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            labelPaint.setTextSize(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 18, dm));
            labelPaint.setShadowLayer(4 * dm.density, 0, dm.density, 0x66000000);
        }
        return labelPaint;
    }

    private static float labelGap(View icon) {
        return 10 * icon.getResources().getDisplayMetrics().density;
    }

    private void drawLabel(Canvas canvas, View icon, Rect iconBounds, String title, float alpha) {
        Paint labelPaint = labelPaint(icon);
        float gap = labelGap(icon);
        float x = iconBounds.right + gap;
        float maxWidth = icon.getWidth() - x - gap;
        if (maxWidth <= 0) return;
        String text = TextUtils.ellipsize(title, new TextPaint(labelPaint), maxWidth, TextUtils.TruncateAt.END).toString();
        Paint.FontMetrics fm = labelPaint.getFontMetrics();
        float y = iconBounds.exactCenterY() - (fm.ascent + fm.descent) / 2f;
        int old = labelPaint.getAlpha();
        labelPaint.setAlpha(Math.round(255 * alpha));
        canvas.drawText(text, x, y, labelPaint);
        labelPaint.setAlpha(old);
    }

    /** The OnePlus header applies: enabled and the phone (not tablet) layout. */
    private boolean phoneHeader(View v) {
        if (!settings.enabled || !settings.header) return false;
        try {
            Object ctx = mLookupContext.invoke(null, v.getContext());
            Object dp = mGetDeviceProfile.invoke(ctx);
            return !(Boolean) fIsTablet.get(dp);
        } catch (ReflectiveOperationException | RuntimeException e) {
            return false;
        }
    }

    /** True when the stacked layout applies to this RecentsView (phone layout, enabled). */
    private boolean active(View rv) {
        if (!settings.enabled) return false;
        try {
            Object dp = mGetDeviceProfile.invoke(fContainer.get(rv));
            return !(Boolean) fIsTablet.get(dp);
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    private int spacingFor(View rv, int stock) throws IllegalAccessException {
        if (!active(rv)) return stock;
        int taskWidth = fTaskWidth.getInt(rv);
        if (taskWidth <= 0) return stock;
        return Math.round(taskWidth * settings.step) - taskWidth;
    }

    /**
     * Places the cards left of the front card. u = how many card steps a card is left of the centre
     * (fractional while scrolling). Its centre goes to -g(u) from the centre of the screen, with
     * g(u) = g1 (1 - q^u) / (1 - q), so the first one shows a strip of "peek" card widths and each
     * further one shows q times less; its scale is 1 - shrink (1 - q2^u) / (1 - q2).
     */
    private void updateStack(ViewGroup rv) {
        try {
            boolean on = active(rv);
            int taskWidth = fTaskWidth.getInt(rv);
            float pageStep = taskWidth + fPageSpacing.getInt(rv);
            int innerWidth = rv.getWidth() - rv.getPaddingLeft() - rv.getPaddingRight();
            float center = rv.getScrollX() + rv.getPaddingLeft() + innerWidth / 2f;
            // Which side the older cards (higher index) are on: -1 left, +1 right. Overview lays out
            // its pages right to left, so don't go by the layout direction.
            int olderSide = olderSide(rv);
            float spread = spread(rv);
            float stockStep = stockStep(rv, taskWidth, pageStep);
            for (int i = 0; i < rv.getChildCount(); i++) {
                View c = rv.getChildAt(i);
                if (!taskViewCls.isInstance(c)) continue;
                float tx = 0f, scale = 1f, label = 0f;
                if (on && taskWidth > 0 && pageStep > 0) {
                    // Include the dismiss slide (cards moving over to fill a removed card's slot)
                    // so cards glide along the stack instead of moving a full flat step and
                    // snapping back when the layout settles.
                    float d = (c.getLeft() + fDismissTx.getFloat(c) + c.getWidth() / 2f - center) / pageStep;
                    label = Math.max(0f, Math.min(1f, 1f - Math.abs(d) * 2.5f));
                    tx = stackTx(d, olderSide, taskWidth, pageStep, stockStep, spread);
                    float u = d * olderSide;
                    if (u > 0f) {
                        scale = 1f - settings.shrink * (1f - (float) Math.pow(SHRINK_DECAY, u)) / (1f - SHRINK_DECAY);
                    }
                    scale += (1f - scale) * spread;
                }
                Float oldLabel = labelAlpha.get(c);
                if (oldLabel == null || oldLabel != label) {
                    labelAlpha.put(c, label);
                    View icon = (View) mGetIconView.invoke(c);
                    if (icon != null) icon.invalidate();
                }
                float[] e = extra.get(c);
                if (e == null) {
                    if (tx == 0f && scale == 1f) continue;
                    e = new float[]{0f, 1f};
                    extra.put(c, e);
                }
                if (e[0] != tx) {
                    e[0] = tx;
                    mApplyTx.invoke(c);
                }
                if (e[1] != scale) {
                    e[1] = scale;
                    mApplyScale.invoke(c);
                }
            }
        } catch (ReflectiveOperationException e) {
            Hook.log("updateStack", e);
        }
    }

    /** 0 in Overview, 1 while the cards are full screen (RecentsView fullscreen progress). */
    private float spread(View rv) throws IllegalAccessException {
        return Math.max(0f, Math.min(1f, fFullscreen.getFloat(rv)));
    }

    /** Card centre-to-centre distance with the stock page spacing. */
    private float stockStep(View rv, int taskWidth, float pageStep) {
        Integer stock = stockSpacing.get(rv);
        return stock == null ? pageStep : taskWidth + stock;
    }

    /**
     * Extra translationX for a card d page steps right of the centre (by layout position). In the
     * stack, older cards tuck in behind the front card; while full screen (spread 1) every card sits
     * at the stock spacing instead.
     */
    private float stackTx(float d, int olderSide, int taskWidth, float pageStep, float stockStep, float spread) {
        float tx = 0f;
        float u = d * olderSide;
        if (u > 0f) {
            float g1 = taskWidth * (settings.peek + settings.shrink / 2f);
            float g = g1 * (1f - (float) Math.pow(PEEK_DECAY, u)) / (1f - PEEK_DECAY);
            tx = -olderSide * (u * pageStep - g); // towards the centre
        }
        return tx + (d * (stockStep - pageStep) - tx) * spread;
    }

    /** {@link #stackTx} for the live app window, whose layout position is offset px right of the centre. */
    private float extraTx(ViewGroup rv, float offset) {
        try {
            int taskWidth = fTaskWidth.getInt(rv);
            float pageStep = taskWidth + fPageSpacing.getInt(rv);
            if (taskWidth <= 0 || pageStep <= 0f) return 0f;
            return stackTx(offset / pageStep, olderSide(rv), taskWidth, pageStep,
                    stockStep(rv, taskWidth, pageStep), spread(rv));
        } catch (IllegalAccessException e) {
            return 0f;
        }
    }

    private int olderSide(ViewGroup rv) {
        View first = null;
        for (int i = 0; i < rv.getChildCount(); i++) {
            View c = rv.getChildAt(i);
            if (!taskViewCls.isInstance(c)) continue;
            if (first == null) {
                first = c;
            } else {
                return c.getLeft() < first.getLeft() ? -1 : 1;
            }
        }
        return -1;
    }

    /** Drawing order: non-card children first, then cards from oldest (highest index) to newest. */
    private int[] computeOrder(ViewGroup rv, int count) {
        int[] out = new int[count];
        int n = 0;
        for (int i = 0; i < count; i++) {
            if (!taskViewCls.isInstance(rv.getChildAt(i))) out[n++] = i;
        }
        for (int i = count - 1; i >= 0; i--) {
            if (taskViewCls.isInstance(rv.getChildAt(i))) out[n++] = i;
        }
        return out;
    }

    private void attach(View rv) {
        if (!views.add(rv)) return;
        mainRv = new java.lang.ref.WeakReference<>((ViewGroup) rv);
        try {
            mSetDrawingOrderEnabled.invoke(rv, true);
        } catch (ReflectiveOperationException e) {
            Hook.log("drawing order", e);
        }
        Context app = rv.getContext().getApplicationContext();
        settings.load(app);

        synchronized (this) {
            if (receiverRegistered) return;
            receiverRegistered = true;
        }
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                onSet(intent);
            }
        };
        // Only root/shell (DUMP holders) can change the layout.
        app.registerReceiver(receiver, new IntentFilter(ACTION_SET), "android.permission.DUMP",
                new Handler(Looper.getMainLooper()), Context.RECEIVER_EXPORTED);
        Hook.log("attached, " + settings);
    }

    private void onSet(Intent intent) {
        if (intent.getBooleanExtra("reset", false)) settings.reset();
        if (intent.hasExtra("enabled")) settings.enabled = intent.getBooleanExtra("enabled", true);
        if (intent.hasExtra("header")) settings.header = intent.getBooleanExtra("header", true);
        if (intent.hasExtra("swap_lock")) settings.swapLock = intent.getBooleanExtra("swap_lock", true);
        if (intent.hasExtra("ram")) settings.ram = intent.getBooleanExtra("ram", true);
        if (intent.hasExtra("focus_previous")) settings.focusPrevious = intent.getBooleanExtra("focus_previous", true);
        if (intent.hasExtra("scale"))
            settings.scale = Settings.clamp(intent.getFloatExtra("scale", 1f), 0.4f, 1f, Settings.DEFAULT_SCALE);
        if (intent.hasExtra("step"))
            settings.step = Settings.clamp(intent.getFloatExtra("step", 1f), 0.3f, 1.2f, Settings.DEFAULT_STEP);
        if (intent.hasExtra("peek"))
            settings.peek = Settings.clamp(intent.getFloatExtra("peek", 0f), 0f, 0.8f, Settings.DEFAULT_PEEK);
        if (intent.hasExtra("shrink"))
            settings.shrink = Settings.clamp(intent.getFloatExtra("shrink", 0f), 0f, 0.3f, Settings.DEFAULT_SHRINK);
        settings.save();
        Hook.log("settings " + settings);
        for (View rv : new ArrayList<>(views)) {
            try {
                // Re-runs the page spacing and the task size, as on an insets change.
                mSetInsets.invoke(rv, new Rect((Rect) fInsets.get(rv)));
                updateStack((ViewGroup) rv);
                rv.invalidate();
                if (intent.getBooleanExtra("dump", false)) dump((ViewGroup) rv);
            } catch (ReflectiveOperationException e) {
                Hook.log("apply", e);
            }
        }
    }

    private void dump(ViewGroup rv) throws IllegalAccessException {
        StringBuilder sb = new StringBuilder("dump: taskWidth=").append(fTaskWidth.getInt(rv))
                .append(" spacing=").append(fPageSpacing.getInt(rv)).append(" stock=").append(stockSpacing.get(rv))
                .append(" scrollX=").append(rv.getScrollX()).append(" pad=").append(rv.getPaddingLeft()).append('/')
                .append(rv.getPaddingRight()).append(" active=").append(active(rv));
        for (int i = 0; i < rv.getChildCount(); i++) {
            View c = rv.getChildAt(i);
            sb.append("\n  ").append(i).append(' ').append(c.getClass().getSimpleName()).append(" l=").append(c.getLeft())
                    .append(" t=").append(c.getTop()).append(" w=").append(c.getWidth()).append(" h=").append(c.getHeight())
                    .append(" tx=").append(c.getTranslationX()).append(" s=").append(c.getScaleX());
        }
        Hook.log(sb.toString());
    }
}
