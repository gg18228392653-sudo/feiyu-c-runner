package com.dayu.crunner;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

final class Motion {
    private Motion() {}

    static void enter(View view, float x, float y) {
        view.animate().setListener(null).cancel();
        if (!ValueAnimator.areAnimatorsEnabled()) {
            view.setAlpha(1f);
            view.setTranslationX(0f);
            view.setTranslationY(0f);
            return;
        }
        view.setAlpha(.55f);
        view.setTranslationX(x);
        view.setTranslationY(y);
        view.animate().alpha(1f).translationX(0f).translationY(0f)
                .setDuration(220).setInterpolator(new DecelerateInterpolator(2f)).start();
    }

    static void exit(View view, float x, float y, Runnable finished) {
        view.animate().setListener(null).cancel();
        if (!ValueAnimator.areAnimatorsEnabled() || !view.isAttachedToWindow()) {
            finished.run();
            return;
        }
        view.setEnabled(false);
        view.animate().alpha(0f).translationX(x).translationY(y).setDuration(180)
                .setInterpolator(new DecelerateInterpolator(1.5f))
                .setListener(new AnimatorListenerAdapter() {
                    private boolean done;
                    @Override public void onAnimationEnd(Animator animation) {
                        if (done) return;
                        done = true;
                        view.animate().setListener(null);
                        view.setEnabled(true);
                        finished.run();
                    }
                }).start();
    }
}
