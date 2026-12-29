// JNI bridge to the shared GPS parser (src/gpsparser.cpp).
#include "gpsparser.h"

#include <jni.h>

namespace {

// Packs a track for Kotlin: [formatCode, then per point: t, valid, lat, lon, speedKmh, heading]
jdoubleArray pack(JNIEnv *env, const dashgps::Track &tr) {
    double code = tr.format.empty() ? 0 : tr.format == "novatek-youqing" ? 1 : 2;
    jsize n = jsize(1 + tr.points.size() * 6);
    jdoubleArray out = env->NewDoubleArray(n);
    if (!out) return nullptr;
    std::vector<double> v;
    v.reserve(size_t(n));
    v.push_back(code);
    for (auto &p : tr.points) {
        v.push_back(p.t);
        v.push_back(p.valid ? 1 : 0);
        v.push_back(p.lat);
        v.push_back(p.lon);
        v.push_back(p.speedKmh);
        v.push_back(p.heading);
    }
    env->SetDoubleArrayRegion(out, 0, n, v.data());
    return out;
}

// Reads through a Kotlin RangeReader (HTTP ranges from the camera).
class JavaReader : public dashgps::Reader {
public:
    JavaReader(JNIEnv *env, jobject reader) : m_env(env), m_reader(reader) {
        jclass c = env->GetObjectClass(reader);
        m_size = env->GetMethodID(c, "size", "()J");
        m_read = env->GetMethodID(c, "read", "(J[BI)Z");
    }
    uint64_t size() const override { return uint64_t(m_env->CallLongMethod(m_reader, m_size)); }
    bool read(uint64_t off, void *buf, size_t n) override {
        if (m_env->ExceptionCheck()) return false;
        jbyteArray b = m_env->NewByteArray(jsize(n));
        if (!b) return false;
        jboolean ok = m_env->CallBooleanMethod(m_reader, m_read, jlong(off), b, jint(n));
        if (m_env->ExceptionCheck()) { m_env->ExceptionClear(); ok = false; }
        if (ok) m_env->GetByteArrayRegion(b, 0, jsize(n), static_cast<jbyte *>(buf));
        m_env->DeleteLocalRef(b);
        return ok;
    }

private:
    JNIEnv *m_env;
    jobject m_reader;
    jmethodID m_size, m_read;
};

} // namespace

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_dev_jey_dashgps_gps_GpsNative_parseFile(JNIEnv *env, jobject, jstring path) {
    const char *p = env->GetStringUTFChars(path, nullptr);
    dashgps::Track tr = dashgps::parseFile(p);
    env->ReleaseStringUTFChars(path, p);
    return pack(env, tr);
}

extern "C" JNIEXPORT jdoubleArray JNICALL
Java_dev_jey_dashgps_gps_GpsNative_parseRemote(JNIEnv *env, jobject, jobject reader) {
    JavaReader r(env, reader);
    dashgps::Track tr = dashgps::parseReader(r, false);
    return pack(env, tr);
}
