package com.gathin.tvhome;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.widget.FrameLayout;

import androidx.dynamicanimation.animation.DynamicAnimation;
import androidx.dynamicanimation.animation.SpringAnimation;
import androidx.dynamicanimation.animation.SpringForce;

/**
 * bento_home's frosted glass card: its slice of the blurred wallpaper ({@link FrostSource}), a light tint, a sheen
 * across the top, a one-pixel rim that is brighter at the top edge, and a soft shadow. Focused, it grows a little on
 * a spring and its rim lights up. With no wallpaper it is a plain translucent card.
 */
class GlassPanel extends FrameLayout implements FrostSource.Listener {
    private final float density;
    private final float radius;
    private final Paint frostPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint tint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sheen = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint rim = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF box = new RectF();
    private final Matrix matrix = new Matrix();
    private final int[] here = new int[2];
    private final SpringAnimation scaleX, scaleY;
    private boolean lit;

    GlassPanel(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        radius = 28 * density;
        setWillNotDraw(false);
        setClipChildren(false);
        tint.setColor(0x24FFFFFF);
        rim.setStyle(Paint.Style.STROKE);
        rim.setStrokeWidth(Math.max(1f, 1.2f * density));
        setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), radius);
            }
        });
        // No elevation: a shadow is recomputed by the GPU on every frame the window redraws, which is every scroll
        // frame on Home; the bright rim already lifts the card off the wallpaper.
        scaleX = spring(DynamicAnimation.SCALE_X);
        scaleY = spring(DynamicAnimation.SCALE_Y);
    }

    private SpringAnimation spring(DynamicAnimation.ViewProperty property) {
        SpringAnimation s = new SpringAnimation(this, property, 1f);
        s.setSpring(new SpringForce(1f).setStiffness(420f).setDampingRatio(0.62f));
        return s;
    }

    /** Focus look: a 3.5% spring grow and a bright rim. */
    void setLit(boolean on) {
        if (lit == on) return;
        lit = on;
        float target = on ? 1.035f : 1f;
        scaleX.animateToFinalPosition(target);
        scaleY.animateToFinalPosition(target);
        // Focused, the glass itself lightens too, so the card reads from across the room, not only its rim.
        tint.setColor(on ? 0x47FFFFFF : 0x24FFFFFF);
        updateShaders();
        invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        FrostSource.listen(this);
    }

    @Override
    protected void onDetachedFromWindow() {
        FrostSource.unlisten(this);
        super.onDetachedFromWindow();
    }

    @Override
    public void onFrostChanged() {
        invalidate();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        // A card drawn at its old size (at start, 1x1 before it was placed) has no texture worth reusing.
        drawn = false;
        box.set(0, 0, w, h);
        updateShaders();
    }

    private void updateShaders() {
        float h = Math.max(1f, getHeight());
        sheen.setShader(new LinearGradient(0, 0, 0, h * 0.45f, 0x2EFFFFFF, 0x00FFFFFF, Shader.TileMode.CLAMP));
        rim.setShader(new LinearGradient(0, 0, 0, h,
                lit ? 0xF2FFFFFF : 0x8CFFFFFF, lit ? 0x66FFFFFF : 0x1FFFFFFF, Shader.TileMode.CLAMP));
    }

    private Bitmap shaderFor;
    private boolean drawn;

    /** Whether this card has rendered at least once (BentoHome asks before reusing its texture). */
    boolean hasDrawn() {
        return drawn;
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        // No clip path anywhere: a clipped draw is a stencil pass on these GPUs. The frost is a bitmap shader filling
        // the rounded rect, one draw, and the tint and sheen are rounded rects of their own.
        Bitmap frost = FrostSource.get();
        View root = getRootView();
        if (frost != null && root != null && root.getWidth() > 0) {
            if (shaderFor != frost) {
                frostPaint.setShader(new android.graphics.BitmapShader(frost, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
                shaderFor = frost;
            }
            // The frost covers the window the way the wallpaper does (centre crop); undo this panel's place in it.
            float W = root.getWidth(), H = root.getHeight();
            float s = Math.max(W / frost.getWidth(), H / frost.getHeight());
            getLocationInWindow(here);
            matrix.setScale(s, s);
            matrix.postTranslate((W - frost.getWidth() * s) / 2f - here[0], (H - frost.getHeight() * s) / 2f - here[1]);
            // Undo the panel's own spring scale so the slice stays put while the card grows.
            float sx = getScaleX(), sy = getScaleY();
            if (sx != 1f || sy != 1f) {
                matrix.postScale(1f / sx, 1f / sy);
            }
            frostPaint.getShader().setLocalMatrix(matrix);
            canvas.drawRoundRect(box, radius, radius, frostPaint);
        } else if (frost == null) {
            shaderFor = null;
        }
        canvas.drawRoundRect(box, radius, radius, tint);
        canvas.drawRoundRect(box, radius, radius, sheen);
        super.dispatchDraw(canvas);
        drawn = true;
        float inset = rim.getStrokeWidth() / 2f;
        canvas.drawRoundRect(inset, inset, getWidth() - inset, getHeight() - inset, radius, radius, rim);
    }
}
