package dev.adrialemany.resonode;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.ViewConfiguration;
import android.view.ViewParent;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

/**
 * Barra de desplazamiento siempre visible en el borde derecho de un RecyclerView.
 * Se dibuja encima de la lista (no necesita cambios en los layouts) y se puede
 * arrastrar para subir o bajar rápido. Un toque sin arrastrar pasa a la fila de
 * debajo, así que el botón ⋮ sigue funcionando aunque la barra esté encima.
 */
public class FastScrollBar extends RecyclerView.ItemDecoration implements RecyclerView.OnItemTouchListener {

    private final RecyclerView rv;
    private final Paint thumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private final int touchSlop;
    private final int thumbWidth;
    private final int thumbWidthDragging;
    private final int trackWidth;
    private final int minThumbHeight;
    private final int edgeMargin;
    private final int touchWidth;
    private final int touchExtra;

    private boolean enabled = false;
    private boolean dragging = false;
    private boolean pendingDrag = false;
    private float downY;
    private float grabOffset;

    private float trackTop, trackBottom, thumbTop, thumbHeight;

    public FastScrollBar(RecyclerView rv) {
        this.rv = rv;
        float d = rv.getResources().getDisplayMetrics().density;
        thumbWidth = Math.round(4 * d);
        thumbWidthDragging = Math.round(7 * d);
        trackWidth = Math.round(2 * d);
        minThumbHeight = Math.round(40 * d);
        edgeMargin = Math.round(3 * d);
        touchWidth = Math.round(36 * d);
        touchExtra = Math.round(12 * d);
        touchSlop = ViewConfiguration.get(rv.getContext()).getScaledTouchSlop();

        thumbPaint.setColor(0xFFF2B327);
        trackPaint.setColor(0x26FFFFFF);

        rv.addItemDecoration(this);
        rv.addOnItemTouchListener(this);
    }

    public void setEnabled(boolean enabled) {
        if (this.enabled == enabled) return;
        this.enabled = enabled;
        dragging = false;
        pendingDrag = false;
        rv.invalidate();
    }

    public void setColor(int color) {
        thumbPaint.setColor(color);
        rv.invalidate();
    }

    private boolean computeGeometry() {
        if (!enabled) return false;
        int range = rv.computeVerticalScrollRange();
        int extent = rv.computeVerticalScrollExtent();
        if (extent <= 0 || range <= extent) return false;

        trackTop = rv.getPaddingTop() + edgeMargin;
        trackBottom = rv.getHeight() - rv.getPaddingBottom() - edgeMargin;
        float trackLen = trackBottom - trackTop;
        if (trackLen <= minThumbHeight) return false;

        thumbHeight = Math.max(minThumbHeight, trackLen * extent / range);
        float frac = rv.computeVerticalScrollOffset() / (float) (range - extent);
        frac = Math.max(0f, Math.min(1f, frac));
        thumbTop = trackTop + (trackLen - thumbHeight) * frac;
        return true;
    }

    @Override
    public void onDrawOver(@NonNull Canvas c, @NonNull RecyclerView parent, @NonNull RecyclerView.State state) {
        if (!computeGeometry()) return;
        float cx = parent.getWidth() - edgeMargin - thumbWidthDragging / 2f;

        rect.set(cx - trackWidth / 2f, trackTop, cx + trackWidth / 2f, trackBottom);
        c.drawRoundRect(rect, trackWidth, trackWidth, trackPaint);

        float w = dragging ? thumbWidthDragging : thumbWidth;
        rect.set(cx - w / 2f, thumbTop, cx + w / 2f, thumbTop + thumbHeight);
        c.drawRoundRect(rect, w / 2f, w / 2f, thumbPaint);
    }

    private boolean isOnThumb(float x, float y) {
        return computeGeometry()
                && x >= rv.getWidth() - touchWidth
                && y >= thumbTop - touchExtra
                && y <= thumbTop + thumbHeight + touchExtra;
    }

    @Override
    public boolean onInterceptTouchEvent(@NonNull RecyclerView parent, @NonNull MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pendingDrag = isOnThumb(e.getX(), e.getY());
                if (pendingDrag) {
                    downY = e.getY();
                    grabOffset = e.getY() - thumbTop;
                    ViewParent p = parent.getParent();
                    if (p != null) p.requestDisallowInterceptTouchEvent(true);
                }
                return false;
            case MotionEvent.ACTION_MOVE:
                if (pendingDrag && Math.abs(e.getY() - downY) > touchSlop) {
                    pendingDrag = false;
                    dragging = true;
                    parent.stopScroll();
                    parent.invalidate();
                    return true;
                }
                return false;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                pendingDrag = false;
                return false;
            default:
                return false;
        }
    }

    @Override
    public void onTouchEvent(@NonNull RecyclerView parent, @NonNull MotionEvent e) {
        if (!dragging) return;
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_MOVE:
                moveThumbTo(e.getY() - grabOffset);
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragging = false;
                parent.invalidate();
                break;
        }
    }

    private void moveThumbTo(float newThumbTop) {
        if (!computeGeometry()) return;
        float movable = trackBottom - trackTop - thumbHeight;
        float frac = Math.max(0f, Math.min(1f, (newThumbTop - trackTop) / movable));

        RecyclerView.Adapter<?> adapter = rv.getAdapter();
        int count = adapter != null ? adapter.getItemCount() : 0;
        if (frac <= 0f) {
            rv.scrollToPosition(0);
        } else if (frac >= 1f && count > 0) {
            rv.scrollToPosition(count - 1);
        } else {
            int range = rv.computeVerticalScrollRange();
            int extent = rv.computeVerticalScrollExtent();
            int target = Math.round(frac * (range - extent));
            int dy = target - rv.computeVerticalScrollOffset();
            if (dy != 0) rv.scrollBy(0, dy);
        }
        rv.invalidate();
    }

    @Override
    public void onRequestDisallowInterceptTouchEvent(boolean disallowIntercept) { }
}