package app.jarvis.mobile;

import android.app.Activity;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.View;

/**
 * The "game" of the end-to-end tests: a screen with moving content that belongs to another app (the
 * test package, which says it is a game). Unlike Android's own apps, it does not hide other apps'
 * overlays, so the tests can see and touch Jarvis' bubble over it.
 *
 * <p>Plain Java on framework classes only: it runs in the test package's own process, which does not
 * have the app's libraries (such as the Kotlin standard library).
 */
public class StandInGameActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setTitle("TestGame");
        setContentView(new Board(this));
    }

    /** A square that sweeps across the screen, so every frame differs. */
    private static final class Board extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        Board(Context context) {
            super(context);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            long now = SystemClock.uptimeMillis();
            canvas.drawColor(Color.rgb(16, 20, 36));
            int width = Math.max(1, getWidth());
            float size = Math.max(48f, width / 6f);
            float x = (now / 3) % width;
            float y = getHeight() * 0.45f;
            paint.setColor(Color.rgb(255, (int) (now / 10 % 255), 64));
            canvas.drawRect(x, y, x + size, y + size, paint);
            postInvalidateOnAnimation();
        }
    }
}
