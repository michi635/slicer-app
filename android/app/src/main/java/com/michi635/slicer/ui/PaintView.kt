package com.michi635.slicer.ui

import androidx.compose.ui.platform.testTag
import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.viewinterop.AndroidView
import com.michi635.slicer.model.Mesh
import com.michi635.slicer.model.Rotation
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.WeakHashMap
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * What the painting needs to know about a mesh: a normal per triangle and which triangles share an edge, so a tap can
 * colour a whole surface (all connected triangles that bend less than a set angle from one to the next).
 */
class PaintTopology private constructor(private val mesh: Mesh) {
    private val n = mesh.triangleCount
    private val normals = FloatArray(3 * n)
    private val neighbours = IntArray(3 * n) { -1 }

    init {
        val p = mesh.points
        val idx = mesh.indices
        for (t in 0 until n) {
            val a = 3 * idx[3 * t]; val b = 3 * idx[3 * t + 1]; val c = 3 * idx[3 * t + 2]
            val ux = p[b] - p[a]; val uy = p[b + 1] - p[a + 1]; val uz = p[b + 2] - p[a + 2]
            val vx = p[c] - p[a]; val vy = p[c + 1] - p[a + 1]; val vz = p[c + 2] - p[a + 2]
            var nx = uy * vz - uz * vy; var ny = uz * vx - ux * vz; var nz = ux * vy - uy * vx
            val len = sqrt(nx * nx + ny * ny + nz * nz)
            if (len > 0f) { nx /= len; ny /= len; nz /= len }
            normals[3 * t] = nx; normals[3 * t + 1] = ny; normals[3 * t + 2] = nz
        }
        // Edges as (lower vertex, higher vertex) → the first triangle seen with it
        val first = HashMap<Long, Int>(n * 2)
        for (t in 0 until n) for (e in 0 until 3) {
            val v0 = idx[3 * t + e]; val v1 = idx[3 * t + (e + 1) % 3]
            val key = (minOf(v0, v1).toLong() shl 32) or maxOf(v0, v1).toLong()
            val other = first.putIfAbsent(key, t)
            if (other != null && other != t) {
                neighbours[3 * t + e] = other
                for (k in 0 until 3) if (neighbours[3 * other + k] == -1) { neighbours[3 * other + k] = t; break }
            }
        }
    }

    /** All triangles connected to [seed] over edges that bend less than [maxAngle] degrees. */
    fun surface(seed: Int, maxAngle: Float): IntArray {
        if (seed !in 0 until n) return IntArray(0)
        val limit = cos(Math.toRadians(maxAngle.toDouble())).toFloat()
        val seen = BooleanArray(n)
        val stack = ArrayDeque<Int>()
        val out = ArrayList<Int>()
        seen[seed] = true; stack.addLast(seed)
        while (stack.isNotEmpty()) {
            val t = stack.removeLast()
            out += t
            for (k in 0 until 3) {
                val u = neighbours[3 * t + k]
                if (u < 0 || seen[u]) continue
                val dot = normals[3 * t] * normals[3 * u] + normals[3 * t + 1] * normals[3 * u + 1] + normals[3 * t + 2] * normals[3 * u + 2]
                if (dot >= limit) { seen[u] = true; stack.addLast(u) }
            }
        }
        return out.toIntArray()
    }

    /** The triangle a ray (in the mesh's own coordinates) hits first, or -1. Möller–Trumbore. */
    fun pick(ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float): Int {
        val p = mesh.points
        val idx = mesh.indices
        var best = -1
        var bestT = Float.MAX_VALUE
        for (t in 0 until n) {
            val a = 3 * idx[3 * t]; val b = 3 * idx[3 * t + 1]; val c = 3 * idx[3 * t + 2]
            val e1x = p[b] - p[a]; val e1y = p[b + 1] - p[a + 1]; val e1z = p[b + 2] - p[a + 2]
            val e2x = p[c] - p[a]; val e2y = p[c + 1] - p[a + 1]; val e2z = p[c + 2] - p[a + 2]
            val px = dy * e2z - dz * e2y; val py = dz * e2x - dx * e2z; val pz = dx * e2y - dy * e2x
            val det = e1x * px + e1y * py + e1z * pz
            if (abs(det) < 1e-9f) continue
            val inv = 1f / det
            val sx = ox - p[a]; val sy = oy - p[a + 1]; val sz = oz - p[a + 2]
            val u = (sx * px + sy * py + sz * pz) * inv
            if (u < 0f || u > 1f) continue
            val qx = sy * e1z - sz * e1y; val qy = sz * e1x - sx * e1z; val qz = sx * e1y - sy * e1x
            val v = (dx * qx + dy * qy + dz * qz) * inv
            if (v < 0f || u + v > 1f) continue
            val dist = (e2x * qx + e2y * qy + e2z * qz) * inv
            if (dist > 0f && dist < bestT) { bestT = dist; best = t }
        }
        return best
    }

    companion object {
        private val cache = WeakHashMap<Mesh, PaintTopology>()
        @Synchronized fun of(mesh: Mesh): PaintTopology = cache.getOrPut(mesh) { PaintTopology(mesh) }
    }
}

/** What the painting view shows. */
class PaintScene(
    val mesh: Mesh,
    val rotation: Rotation,
    val scale: Double,
    /** Colour of the object (its slot). */
    val base: Color,
    /** Painted slot per triangle, or null. */
    val paint: ByteArray?,
    /** Colour per slot (1-based → index 0). */
    val slotColors: List<Color>,
)

/** One object in 3D for painting: one finger orbits, two fingers zoom, a tap paints, double tap resets the view. */
@Composable
fun PaintView(scene: PaintScene, onTap: (triangle: Int) -> Unit, modifier: Modifier = Modifier) {
    AndroidView(
        factory = { PaintGLView(it) },
        modifier = modifier.testTag("paint3d"),
        update = { v -> v.onTap = onTap; v.show(scene) },
    )
}

@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class PaintGLView(context: Context) : GLSurfaceView(context) {
    var onTap: (Int) -> Unit = {}
    private val renderer = PaintRenderer()
    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            renderer.zoom(detector.scaleFactor); requestRender(); return true
        }
    })
    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            renderer.resetCamera(); requestRender(); return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            val t = renderer.pick(e.x, e.y, width, height)
            if (t >= 0) onTap(t)
            return true
        }
    })
    private var lastX = 0f
    private var lastY = 0f

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 24, 0)
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun show(scene: PaintScene) {
        renderer.scene = scene
        requestRender()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = event.x; lastY = event.y }
            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount == 1 && !scaleDetector.isInProgress) {
                    renderer.orbit(event.x - lastX, event.y - lastY)
                    requestRender()
                }
                lastX = event.x; lastY = event.y
            }
        }
        parent?.requestDisallowInterceptTouchEvent(true)
        return true
    }
}

private class PaintRenderer : GLSurfaceView.Renderer {
    @Volatile var scene: PaintScene? = null
    @Volatile private var azimuth = 30f
    @Volatile private var elevation = 25f
    @Volatile private var distanceFactor = 1f
    /** proj * view * model of the last frame, for picking. */
    @Volatile private var mvp: FloatArray? = null

    private var program = 0
    private var buffers = IntArray(2)
    private var uploadedMesh: Mesh? = null
    private var uploadedPaint: ByteArray? = null
    private var uploadedColors: List<Color>? = null
    private var uploadedBase: Color? = null
    private var vertexCount = 0
    private var width = 1
    private var height = 1

    fun orbit(dx: Float, dy: Float) {
        azimuth -= dx * 0.4f
        elevation = (elevation + dy * 0.4f).coerceIn(-89f, 89f)
    }

    fun zoom(f: Float) { distanceFactor = (distanceFactor / f).coerceIn(0.2f, 5f) }
    fun resetCamera() { azimuth = 30f; elevation = 25f; distanceFactor = 1f }

    /** Triangle under a screen point, or -1. */
    fun pick(x: Float, y: Float, w: Int, h: Int): Int {
        val s = scene ?: return -1
        val m = mvp ?: return -1
        val inv = FloatArray(16)
        if (!Matrix.invertM(inv, 0, m, 0)) return -1
        val nx = 2f * x / w - 1f
        val ny = 1f - 2f * y / h
        fun unproject(z: Float): FloatArray {
            val out = FloatArray(4)
            Matrix.multiplyMV(out, 0, inv, 0, floatArrayOf(nx, ny, z, 1f), 0)
            return floatArrayOf(out[0] / out[3], out[1] / out[3], out[2] / out[3])
        }
        val a = unproject(-1f)
        val b = unproject(1f)
        return PaintTopology.of(s.mesh).pick(a[0], a[1], a[2], b[0] - a[0], b[1] - a[1], b[2] - a[2])
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = link(VERTEX, FRAGMENT)
        GLES30.glGenBuffers(2, buffers, 0)
        uploadedMesh = null
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        width = w.coerceAtLeast(1); height = h.coerceAtLeast(1)
        GLES30.glViewport(0, 0, width, height)
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClearColor(0.11f, 0.12f, 0.14f, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        val s = scene ?: return
        upload(s)

        // Object rotated and scaled as on the plate, centred on the origin
        val model = FloatArray(16)
        Matrix.setIdentityM(model, 0)
        Matrix.rotateM(model, 0, s.rotation.z.toFloat(), 0f, 0f, 1f)
        Matrix.rotateM(model, 0, s.rotation.y.toFloat(), 0f, 1f, 0f)
        Matrix.rotateM(model, 0, s.rotation.x.toFloat(), 1f, 0f, 0f)
        Matrix.scaleM(model, 0, s.scale.toFloat(), s.scale.toFloat(), s.scale.toFloat())
        val size = (max(s.mesh.sizeX, max(s.mesh.sizeY, s.mesh.sizeZ)) * s.scale).toFloat().coerceAtLeast(1f)
        val d = size * 3.4f * distanceFactor
        val az = Math.toRadians(azimuth.toDouble()); val el = Math.toRadians(elevation.toDouble())
        val view = FloatArray(16); val proj = FloatArray(16); val vp = FloatArray(16); val all = FloatArray(16)
        Matrix.setLookAtM(view, 0, (d * cos(el) * sin(az)).toFloat(), (-d * cos(el) * cos(az)).toFloat(), (d * sin(el)).toFloat(), 0f, 0f, 0f, 0f, 0f, 1f)
        Matrix.perspectiveM(proj, 0, 35f, width.toFloat() / height, d * 0.02f, d * 4f)
        Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
        Matrix.multiplyMM(all, 0, vp, 0, model, 0)
        mvp = all

        GLES30.glUseProgram(program)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uMvp"), 1, false, vp, 0)
        GLES30.glUniformMatrix4fv(GLES30.glGetUniformLocation(program, "uModel"), 1, false, model, 0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[0])
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 12, 0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[1])
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 12, 0)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, vertexCount)
        GLES30.glDisableVertexAttribArray(0)
        GLES30.glDisableVertexAttribArray(1)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    /** Positions once per mesh; colours again whenever the painting or the slot colours change. */
    private fun upload(s: PaintScene) {
        val mesh = s.mesh
        val n = mesh.triangleCount
        if (uploadedMesh !== mesh) {
            val pos = ByteBuffer.allocateDirect(n * 9 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            for (i in mesh.indices) { pos.put(mesh.points[3 * i]); pos.put(mesh.points[3 * i + 1]); pos.put(mesh.points[3 * i + 2]) }
            pos.position(0)
            GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[0])
            GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, n * 9 * 4, pos, GLES30.GL_STATIC_DRAW)
            vertexCount = n * 3
            uploadedMesh = mesh
            uploadedPaint = null; uploadedColors = null
        }
        if (uploadedPaint === s.paint && uploadedColors == s.slotColors && uploadedBase == s.base && uploadedColors != null) return
        val col = ByteBuffer.allocateDirect(n * 9 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (t in 0 until n) {
            val slot = s.paint?.getOrNull(t)?.toInt() ?: 0
            val c = if (slot > 0) s.slotColors.getOrElse(slot - 1) { s.base } else s.base
            repeat(3) { col.put(c.red); col.put(c.green); col.put(c.blue) }
        }
        col.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffers[1])
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, n * 9 * 4, col, GLES30.GL_DYNAMIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        uploadedPaint = s.paint; uploadedColors = s.slotColors; uploadedBase = s.base
    }

    private fun link(vs: String, fs: String): Int {
        fun compile(type: Int, src: String) = GLES30.glCreateShader(type).also { GLES30.glShaderSource(it, src); GLES30.glCompileShader(it) }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, compile(GLES30.GL_VERTEX_SHADER, vs))
        GLES30.glAttachShader(p, compile(GLES30.GL_FRAGMENT_SHADER, fs))
        GLES30.glLinkProgram(p)
        return p
    }

    companion object {
        const val VERTEX = """#version 300 es
uniform mat4 uMvp;
uniform mat4 uModel;
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aColor;
out vec3 vWorld;
out vec3 vColor;
void main() {
    vec4 w = uModel * vec4(aPos, 1.0);
    vWorld = w.xyz;
    vColor = aColor;
    gl_Position = uMvp * w;
}
"""
        const val FRAGMENT = """#version 300 es
precision highp float;
in vec3 vWorld;
in vec3 vColor;
out vec4 fragColor;
void main() {
    vec3 n = normalize(cross(dFdx(vWorld), dFdy(vWorld)));
    vec3 l = normalize(vec3(-0.3, -0.5, 1.0));
    float d = abs(dot(n, l));
    fragColor = vec4(vColor * (0.35 + 0.65 * d), 1.0);
}
"""
    }
}
