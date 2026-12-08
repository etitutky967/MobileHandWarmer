package com.firewarmer.app;

import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Şömine ateşini GPU'da shader ile çizer (video dosyası gerekmez).
 * Her piksel için fraktal gürültü (fbm) hesaplanır; bu hem gerçekçi alev
 * hareketi verir hem de GPU'yu da çalıştırıp ek ısı üretir.
 */
public class FireRenderer implements GLSurfaceView.Renderer {

    private static final String VERTEX =
            "attribute vec2 aPos;\n" +
            "varying vec2 vUv;\n" +
            "void main(){ vUv = aPos*0.5+0.5; gl_Position = vec4(aPos,0.0,1.0); }";

    private static final String FRAGMENT =
            "precision highp float;\n" +
            "varying vec2 vUv;\n" +
            "uniform float uTime;\n" +
            "uniform vec2 uRes;\n" +
            "uniform float uOctaves;\n" +
            "float hash(vec2 p){ p = fract(p*vec2(123.34,456.21)); p += dot(p,p+45.32); return fract(p.x*p.y); }\n" +
            "float noise(vec2 p){ vec2 i=floor(p); vec2 f=fract(p); vec2 u=f*f*(3.0-2.0*f);\n" +
            "  return mix(mix(hash(i),hash(i+vec2(1,0)),u.x), mix(hash(i+vec2(0,1)),hash(i+vec2(1,1)),u.x), u.y); }\n" +
            "float fbm(vec2 p){ float v=0.0; float a=0.5;\n" +
            "  for(int i=0;i<10;i++){ if(float(i)>=uOctaves) break; v+=a*noise(p); p=p*2.02+vec2(1.7,9.2); a*=0.5; }\n" +
            "  return v; }\n" +
            "void main(){\n" +
            "  vec2 uv = vUv; float aspect = uRes.x/uRes.y;\n" +
            "  vec2 p = vec2((uv.x-0.5)*aspect, uv.y);\n" +
            "  float t = uTime;\n" +
            "  vec2 q = vec2(p.x*3.0, p.y*2.0 - t*1.6);\n" +
            "  float n = fbm(q + fbm(q*1.5 + vec2(0.0,-t*0.8)));\n" +
            "  float width = 0.55 + 0.25*sin(t*0.7);\n" +
            "  float shape = 1.0 - smoothstep(0.0, width, abs(p.x)*(1.2+p.y*1.5));\n" +
            "  float heat = shape * (1.25 - p.y*1.35) * (n*1.6);\n" +
            "  heat = clamp(heat, 0.0, 1.5);\n" +
            "  vec3 col = vec3(1.6,0.55,0.12)*heat + vec3(1.0,0.9,0.5)*pow(heat,4.0)*0.6;\n" +
            "  float logs = smoothstep(0.12,0.0,abs(p.y-0.06)) * smoothstep(0.75,0.3,abs(p.x));\n" +
            "  col = mix(col, vec3(0.18,0.08,0.03)+col*0.6, logs*0.7);\n" +
            "  float ember = step(0.985, hash(floor(vec2(p.x*60.0, p.y*60.0 - t*25.0)))) * smoothstep(0.9,0.2,p.y) * shape;\n" +
            "  col += vec3(1.0,0.5,0.1)*ember;\n" +
            "  col += vec3(0.06,0.02,0.0)*(1.0-uv.y);\n" +
            "  gl_FragColor = vec4(col,1.0);\n" +
            "}";

    private int program, aPos, uTime, uRes, uOctaves;
    private FloatBuffer quad;
    private int width = 1, height = 1;
    private final long startMs = SystemClock.elapsedRealtime();
    private volatile float octaves = 7f; // ısı seviyesiyle artar → daha fazla GPU işi

    public void setDetail(int heatPercent) {
        octaves = 4f + 6f * heatPercent / 100f; // 4..10
    }

    @Override
    public void onSurfaceCreated(GL10 gl, EGLConfig config) {
        float[] verts = {-1, -1, 1, -1, -1, 1, 1, 1};
        quad = ByteBuffer.allocateDirect(verts.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(verts).position(0);

        int vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT);
        program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        aPos = GLES20.glGetAttribLocation(program, "aPos");
        uTime = GLES20.glGetUniformLocation(program, "uTime");
        uRes = GLES20.glGetUniformLocation(program, "uRes");
        uOctaves = GLES20.glGetUniformLocation(program, "uOctaves");
    }

    @Override
    public void onSurfaceChanged(GL10 gl, int w, int h) {
        width = w;
        height = h;
        GLES20.glViewport(0, 0, w, h);
    }

    @Override
    public void onDrawFrame(GL10 gl) {
        GLES20.glUseProgram(program);
        GLES20.glUniform1f(uTime, (SystemClock.elapsedRealtime() - startMs) / 1000f);
        GLES20.glUniform2f(uRes, width, height);
        GLES20.glUniform1f(uOctaves, octaves);
        GLES20.glEnableVertexAttribArray(aPos);
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) {
            throw new RuntimeException("Shader hatası: " + GLES20.glGetShaderInfoLog(s));
        }
        return s;
    }
}
