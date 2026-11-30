package com.externalesp;

import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import org.joml.Vector2f;
import org.joml.Vector4f;

import java.util.Arrays;
import java.util.List;

/**
 * Pure 3D-to-2D projection math producing normalized [0.0..1.0] client-area coordinates
 * with a top-left origin, including near-plane clipped 3D wireframe boxes and polylines.
 */
public final class EspProjector {
    public static final float NEAR_W = 0.01f;

    public static final int[][] CUBE_EDGES = {
        {0, 1}, {1, 3}, {3, 2}, {2, 0},
        {4, 5}, {5, 7}, {7, 6}, {6, 4},
        {0, 4}, {1, 5}, {2, 6}, {3, 7}
    };

    private static final class Scratch {
        final Vector4f clip = new Vector4f();
        final Vector2f pt = new Vector2f();
        final float[] cx = new float[8];
        final float[] cy = new float[8];
        final float[] cw = new float[8];
        final float[] edgeTmp = new float[CUBE_EDGES.length * 4];
        float[] polyTmp = new float[512];
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    private EspProjector() {
    }

    public record Rect(float x, float y, float w, float h) {
    }

    public record ProjectedBox(Rect rect, float[] corners16, float[] clippedEdges) {
    }

    /**
     * Projects a camera-relative 3D point into normalized [0.0..1.0] screen coordinates (top-left origin).
     * Returns false if the point is behind the camera (clip.w <= 0) or non-finite.
     */
    public static boolean projectPoint(Matrix4fc projModelView, double dx, double dy, double dz, Vector4f clipTmp, Vector2f out) {
        clipTmp.set((float) dx, (float) dy, (float) dz, 1.0f).mul(projModelView);
        if (!Float.isFinite(clipTmp.x) || !Float.isFinite(clipTmp.y) || !Float.isFinite(clipTmp.w) || clipTmp.w <= 0.0f) {
            return false;
        }
        float invW = 1.0f / clipTmp.w;
        float ndcX = clipTmp.x * invW;
        float ndcY = clipTmp.y * invW;
        out.set(ndcX * 0.5f + 0.5f, 0.5f - ndcY * 0.5f);
        return true;
    }

    /**
     * Projects an axis-aligned bounding box into a clamped normalized [0.0..1.0] screen rectangle.
     * Corners behind the camera (clip.w <= 0) are rejected; partially-onscreen boxes are clamped;
     * completely offscreen or degenerate boxes return null.
     */
    public static Rect projectAabb(
        Matrix4fc projModelView,
        double camX, double camY, double camZ,
        double minX, double minY, double minZ,
        double maxX, double maxY, double maxZ
    ) {
        Scratch s = SCRATCH.get();
        Vector4f clip = s.clip;
        Vector2f pt = s.pt;

        float sMinX = Float.POSITIVE_INFINITY;
        float sMinY = Float.POSITIVE_INFINITY;
        float sMaxX = Float.NEGATIVE_INFINITY;
        float sMaxY = Float.NEGATIVE_INFINITY;
        int visibleCorners = 0;

        double dx0 = minX - camX;
        double dx1 = maxX - camX;
        double dy0 = minY - camY;
        double dy1 = maxY - camY;
        double dz0 = minZ - camZ;
        double dz1 = maxZ - camZ;

        for (int i = 0; i < 8; i++) {
            double x = (i & 1) == 0 ? dx0 : dx1;
            double y = (i & 2) == 0 ? dy0 : dy1;
            double z = (i & 4) == 0 ? dz0 : dz1;
            if (!projectPoint(projModelView, x, y, z, clip, pt)) {
                continue;
            }
            visibleCorners++;
            if (pt.x < sMinX) sMinX = pt.x;
            if (pt.y < sMinY) sMinY = pt.y;
            if (pt.x > sMaxX) sMaxX = pt.x;
            if (pt.y > sMaxY) sMaxY = pt.y;
        }

        if (visibleCorners == 0) {
            return null;
        }
        return clampRect(sMinX, sMinY, sMaxX, sMaxY);
    }

    /**
     * Projects an AABB into true 3D wireframe data plus a clamped 2D bounding Rect.
     * - When all 8 corners have clip.w > 0.01f: returns 16 floats in corners16 ([x0,y0..x7,y7]), clippedEdges=null.
     * - When straddling the near plane: clips each of the 12 cube edges against w=0.01f in clip space,
     *   returning [ax,ay,bx,by,...] in clippedEdges, corners16=null.
     * - Returns null if behind camera or completely offscreen.
     */
    public static ProjectedBox projectAabb3d(
        Matrix4fc projModelView,
        double camX, double camY, double camZ,
        double minX, double minY, double minZ,
        double maxX, double maxY, double maxZ
    ) {
        Scratch s = SCRATCH.get();
        float[] cx = s.cx;
        float[] cy = s.cy;
        float[] cw = s.cw;
        Vector4f clip = s.clip;

        double dx0 = minX - camX;
        double dx1 = maxX - camX;
        double dy0 = minY - camY;
        double dy1 = maxY - camY;
        double dz0 = minZ - camZ;
        double dz1 = maxZ - camZ;

        int inFrontCount = 0;
        for (int i = 0; i < 8; i++) {
            double x = (i & 1) == 0 ? dx0 : dx1;
            double y = (i & 2) == 0 ? dy0 : dy1;
            double z = (i & 4) == 0 ? dz0 : dz1;
            clip.set((float) x, (float) y, (float) z, 1.0f).mul(projModelView);
            if (!Float.isFinite(clip.x) || !Float.isFinite(clip.y) || !Float.isFinite(clip.w)) {
                return null;
            }
            cx[i] = clip.x;
            cy[i] = clip.y;
            cw[i] = clip.w;
            if (clip.w > NEAR_W) {
                inFrontCount++;
            }
        }

        if (inFrontCount == 0) {
            return null;
        }

        float sMinX = Float.POSITIVE_INFINITY;
        float sMinY = Float.POSITIVE_INFINITY;
        float sMaxX = Float.NEGATIVE_INFINITY;
        float sMaxY = Float.NEGATIVE_INFINITY;

        if (inFrontCount == 8) {
            float[] corners16 = new float[16];
            for (int i = 0; i < 8; i++) {
                float invW = 1.0f / cw[i];
                float sx = (cx[i] * invW) * 0.5f + 0.5f;
                float sy = 0.5f - (cy[i] * invW) * 0.5f;
                if (!Float.isFinite(sx) || !Float.isFinite(sy)) {
                    return null;
                }
                corners16[i * 2] = sx;
                corners16[i * 2 + 1] = sy;
                if (sx < sMinX) sMinX = sx;
                if (sy < sMinY) sMinY = sy;
                if (sx > sMaxX) sMaxX = sx;
                if (sy > sMaxY) sMaxY = sy;
            }
            Rect rect = clampRect(sMinX, sMinY, sMaxX, sMaxY);
            if (rect == null) {
                return null;
            }
            return new ProjectedBox(rect, corners16, null);
        }

        float[] tmp = s.edgeTmp;
        int len = 0;

        for (int[] edge : CUBE_EDGES) {
            int a = edge[0];
            int b = edge[1];
            float wa = cw[a];
            float wb = cw[b];
            boolean inA = wa > NEAR_W;
            boolean inB = wb > NEAR_W;
            if (!inA && !inB) {
                continue;
            }

            float ax = cx[a], ay = cy[a], aw = wa;
            float bx = cx[b], by = cy[b], bw = wb;

            if (inA && !inB) {
                float t = (NEAR_W - wa) / (wb - wa);
                bx = ax + t * (bx - ax);
                by = ay + t * (by - ay);
                bw = NEAR_W;
            } else if (!inA) {
                float t = (NEAR_W - wa) / (wb - wa);
                ax = ax + t * (bx - ax);
                ay = ay + t * (by - ay);
                aw = NEAR_W;
            }

            float invWa = 1.0f / aw;
            float invWb = 1.0f / bw;
            float sax = (ax * invWa) * 0.5f + 0.5f;
            float say = 0.5f - (ay * invWa) * 0.5f;
            float sbx = (bx * invWb) * 0.5f + 0.5f;
            float sby = 0.5f - (by * invWb) * 0.5f;
            if (!Float.isFinite(sax) || !Float.isFinite(say) || !Float.isFinite(sbx) || !Float.isFinite(sby)) {
                continue;
            }

            tmp[len++] = sax;
            tmp[len++] = say;
            tmp[len++] = sbx;
            tmp[len++] = sby;

            if (sax < sMinX) sMinX = sax;
            if (say < sMinY) sMinY = say;
            if (sax > sMaxX) sMaxX = sax;
            if (say > sMaxY) sMaxY = say;
            if (sbx < sMinX) sMinX = sbx;
            if (sby < sMinY) sMinY = sby;
            if (sbx > sMaxX) sMaxX = sbx;
            if (sby > sMaxY) sMaxY = sby;
        }

        if (len == 0) {
            return null;
        }
        Rect rect = clampRect(sMinX, sMinY, sMaxX, sMaxY);
        if (rect == null) {
            return null;
        }
        return new ProjectedBox(rect, null, Arrays.copyOf(tmp, len));
    }

    /**
     * Projects a 3D world-space polyline into clipped screen-space [x0,y0, x1,y1, ...] floats.
     * Points behind the camera (clip.w <= NEAR_W) are skipped cleanly; near-plane crossings
     * are clipped onto w = NEAR_W so arcs enter/leave the viewport smoothly.
     */
    public static float[] projectPolyline(
        Matrix4fc projModelView,
        double camX, double camY, double camZ,
        List<Vec3> worldPts
    ) {
        if (worldPts == null || worldPts.isEmpty()) {
            return new float[0];
        }
        Scratch s = SCRATCH.get();
        int needed = (worldPts.size() + 4) * 2;
        if (s.polyTmp.length < needed) {
            s.polyTmp = new float[Math.max(needed, s.polyTmp.length * 2)];
        }
        float[] tmp = s.polyTmp;
        int len = 0;

        Vector4f clip = s.clip;
        boolean hasPrev = false;
        boolean prevIn = false;
        float prevCx = 0f, prevCy = 0f, prevCw = 0f;

        for (Vec3 pt : worldPts) {
            clip.set((float) (pt.x - camX), (float) (pt.y - camY), (float) (pt.z - camZ), 1.0f).mul(projModelView);
            if (!Float.isFinite(clip.x) || !Float.isFinite(clip.y) || !Float.isFinite(clip.w)) {
                hasPrev = false;
                continue;
            }

            boolean currIn = clip.w > NEAR_W;
            if (hasPrev && prevIn != currIn) {
                float denom = clip.w - prevCw;
                if (Math.abs(denom) > 1e-6f) {
                    float t = (NEAR_W - prevCw) / denom;
                    float ix = prevCx + t * (clip.x - prevCx);
                    float iy = prevCy + t * (clip.y - prevCy);
                    float sx = (ix / NEAR_W) * 0.5f + 0.5f;
                    float sy = 0.5f - (iy / NEAR_W) * 0.5f;
                    if (Float.isFinite(sx) && Float.isFinite(sy) && Math.abs(sx) <= 4.0f && Math.abs(sy) <= 4.0f) {
                        if (len + 2 > tmp.length) {
                            tmp = Arrays.copyOf(tmp, tmp.length * 2);
                            s.polyTmp = tmp;
                        }
                        tmp[len++] = sx;
                        tmp[len++] = sy;
                    }
                }
            }

            if (currIn) {
                float invW = 1.0f / clip.w;
                float sx = (clip.x * invW) * 0.5f + 0.5f;
                float sy = 0.5f - (clip.y * invW) * 0.5f;
                if (Float.isFinite(sx) && Float.isFinite(sy)) {
                    if (len + 2 > tmp.length) {
                        tmp = Arrays.copyOf(tmp, tmp.length * 2);
                        s.polyTmp = tmp;
                    }
                    tmp[len++] = sx;
                    tmp[len++] = sy;
                }
            }

            prevCx = clip.x;
            prevCy = clip.y;
            prevCw = clip.w;
            prevIn = currIn;
            hasPrev = true;
        }

        return Arrays.copyOf(tmp, len);
    }

    /**
     * Projects a single world-space point into [sx, sy], or returns null if behind the camera.
     */
    public static float[] projectSinglePoint(
        Matrix4fc projModelView,
        double camX, double camY, double camZ,
        Vec3 worldPt
    ) {
        if (worldPt == null) {
            return null;
        }
        Scratch s = SCRATCH.get();
        if (!projectPoint(projModelView, worldPt.x - camX, worldPt.y - camY, worldPt.z - camZ, s.clip, s.pt)) {
            return null;
        }
        if (s.pt.x < -0.2f || s.pt.x > 1.2f || s.pt.y < -0.2f || s.pt.y > 1.2f) {
            return null;
        }
        return new float[]{s.pt.x, s.pt.y};
    }

    private static Rect clampRect(float sMinX, float sMinY, float sMaxX, float sMaxY) {
        if (sMaxX <= sMinX || sMaxY <= sMinY) {
            return null;
        }
        if (sMaxX <= 0.0f || sMinX >= 1.0f || sMaxY <= 0.0f || sMinY >= 1.0f) {
            return null;
        }
        float cx0 = Math.max(0.0f, Math.min(1.0f, sMinX));
        float cy0 = Math.max(0.0f, Math.min(1.0f, sMinY));
        float cx1 = Math.max(0.0f, Math.min(1.0f, sMaxX));
        float cy1 = Math.max(0.0f, Math.min(1.0f, sMaxY));
        float w = cx1 - cx0;
        float h = cy1 - cy0;
        if (w <= 0.0f || h <= 0.0f) {
            return null;
        }
        return new Rect(cx0, cy0, w, h);
    }
}
