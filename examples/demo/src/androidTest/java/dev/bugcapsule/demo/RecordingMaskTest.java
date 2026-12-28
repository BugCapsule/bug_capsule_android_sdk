package dev.bugcapsule.demo;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.widget.FrameLayout;
import android.widget.TextView;
import androidx.test.core.app.ActivityScenario;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import dev.bugcapsule.android.experience.FrameRecorder;
import org.junit.Test;
import org.junit.runner.RunWith;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/** Check real Android drawing and window coordinates before JPEG encoding. */
@RunWith(AndroidJUnit4.class)
public class RecordingMaskTest {
    @Test
    public void scaledPrivateViewLeavesNoVisibleEdge() {
        try (ActivityScenario<MainActivity> scenario = ActivityScenario.launch(MainActivity.class)) {
            scenario.onActivity(activity -> {
                FrameLayout root = new FrameLayout(activity);
                root.setBackgroundColor(Color.WHITE);
                TextView secret = new TextView(activity);
                secret.setBackgroundColor(Color.MAGENTA);
                root.addView(secret);
                activity.addContentView(root, new FrameLayout.LayoutParams(1000, 500));
                root.layout(0, 0, 1000, 500);
                secret.layout(16, 26, 211, 231);
                assertTrue(secret.isAttachedToWindow());
                Bitmap raw = Bitmap.createBitmap(1000, 500, Bitmap.Config.ARGB_8888);
                root.draw(new Canvas(raw));
                assertEquals(Color.MAGENTA, raw.getPixel(16, 26));
                assertEquals(Color.MAGENTA, raw.getPixel(210, 230));
                raw.recycle();
                for (int scroll = 0; scroll <= 5; scroll++) {
                    root.scrollTo(0, scroll);
                    Bitmap masked = FrameRecorder.Companion.render(root, true);
                    assertNotNull(masked);
                    try {
                        assertEquals(480, masked.getWidth());
                        assertEquals(Color.WHITE, masked.getPixel(1, 1));
                        int top = (int) Math.floor((26 - scroll) * 0.48);
                        int bottom = (int) Math.ceil((231 - scroll) * 0.48);
                        for (int y = top; y < bottom; ++y) {
                            for (int x = 7; x < 102; ++x) {
                                assertEquals(Color.rgb(158, 158, 158), masked.getPixel(x, y));
                            }
                        }
                    } finally {
                        masked.recycle();
                    }
                }
            });
        }
    }
}
