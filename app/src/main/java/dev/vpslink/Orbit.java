package dev.vpslink;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.View;

/** A contour field behind the controls and a separate, accessible power button. */
final class Orbit extends View {
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final boolean button;
    private final float dp;
    private int state;

    Orbit(Context context, boolean button) {
        super(context);
        this.button = button;
        dp = getResources().getDisplayMetrics().density;
    }

    void setState(int value) {
        if (state != value) {
            state = value;
            invalidate();
        }
    }

    @Override protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        float x = w/2, y = h/2;
        if (!button) {
            Path mask = new Path();
            mask.addRoundRect(new RectF(0,0,w,h), 28*dp,28*dp,Path.Direction.CW);
            ink.setStyle(Paint.Style.FILL);
            // The contour stroke leaves a translucent Paint behind on every draw.
            ink.setAlpha(255);
            ink.setShader(new LinearGradient(0,0,w,h,0xff125751,0xff062d30, Shader.TileMode.CLAMP));
            c.drawPath(mask,ink);
            ink.setShader(null);
            c.clipPath(mask);
            ink.setStyle(Paint.Style.STROKE);
            ink.setStrokeWidth(.8f * dp);
            ink.setColor(0x2253CFB1);
            for (int side = 0; side < 2; side++) {
                c.save();
                if (side == 1) c.rotate(180,x,h*.42f);
                for (int i=0; i<22; i++) {
                    float d = i*7*dp;
                    Path wave = new Path();
                    wave.moveTo(-12*dp, d-6*dp);
                    wave.cubicTo(w*.42f-d*.44f,h*.14f+d*.68f,
                            -w*.10f,h*.34f+d*.8f,w*.32f-d,h*.67f+d*.35f);
                    c.drawPath(wave,ink);
                }
                c.restore();
            }
            return;
        }
        float radius = Math.min(w,h)/2;
        float progress = (float)(android.os.SystemClock.uptimeMillis()%1800)/1800;
        int tint = state == TunnelService.UNVERIFIED ? 0xffffd493 : 0xff9af2ce;
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeWidth(dp);
        ink.setColor(0x3569f1ce);
        c.drawCircle(x,y,radius-dp,ink);
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(0x2469f1ce);
        c.drawCircle(x,y,radius-9*dp,ink);
        if (state==TunnelService.STARTING || state==TunnelService.CHECKING) {
            ink.setStyle(Paint.Style.STROKE);
            ink.setColor(tint);
            ink.setStrokeWidth(3*dp);
            c.drawArc(2*dp,2*dp,w-2*dp,h-2*dp,360*progress,90,false,ink);
            postInvalidateOnAnimation();
        }
        ink.setStyle(Paint.Style.FILL);
        ink.setColor(isPressed() ? Color.WHITE : tint);
        c.drawCircle(x,y,radius-17*dp,ink);
        ink.setStyle(Paint.Style.STROKE);
        ink.setStrokeCap(Paint.Cap.ROUND);
        ink.setStrokeWidth(4*dp);
        ink.setColor(0xff07463F);
        float r = 18*dp;
        c.drawArc(x-r,y-r+2*dp,x+r,y+r+2*dp,-52,284,false,ink);
        c.drawLine(x,y-20*dp,x,y-dp,ink);
    }

    @Override protected void drawableStateChanged() { super.drawableStateChanged(); invalidate(); }
}
