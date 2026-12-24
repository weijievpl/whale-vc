// com.rvc.app.nativeengine.AndroidCpuPin 的 JNI 桥：读、写线程的核掩码（第 n 位 = cpu n）。
// 线程号传 0 表示当前线程，与系统调用本身的约定一致。
#include <jni.h>

#include <sched.h>
#include <sys/types.h>

#include <cstddef>
#include <cstdint>

namespace {
constexpr std::size_t kMaskBits = 64;
}  // namespace

/** 读不到（线程已经退出等）时返回 0。 */
extern "C" JNIEXPORT jlong JNICALL
Java_com_rvc_app_nativeengine_AndroidCpuPin_nativeReadMask(JNIEnv*, jobject, jint thread_id) {
    cpu_set_t cores;
    CPU_ZERO(&cores);
    if (thread_id < 0 || sched_getaffinity(static_cast<pid_t>(thread_id), sizeof(cores), &cores) != 0) return 0;
    std::uint64_t mask = 0;
    for (std::size_t cpu = 0; cpu < kMaskBits; ++cpu)
        if (CPU_ISSET(cpu, &cores)) mask |= std::uint64_t{1} << cpu;
    return static_cast<jlong>(mask);
}

/** 内核会再与进程的 cpuset 取交集，实际生效的核以写完之后再读一次为准。 */
extern "C" JNIEXPORT jboolean JNICALL
Java_com_rvc_app_nativeengine_AndroidCpuPin_nativeWriteMask(JNIEnv*, jobject, jint thread_id, jlong mask) {
    const auto wanted = static_cast<std::uint64_t>(mask);
    if (thread_id < 0 || wanted == 0) return JNI_FALSE;
    cpu_set_t cores;
    CPU_ZERO(&cores);
    for (std::size_t cpu = 0; cpu < kMaskBits; ++cpu)
        if (((wanted >> cpu) & 1U) != 0) CPU_SET(cpu, &cores);
    return sched_setaffinity(static_cast<pid_t>(thread_id), sizeof(cores), &cores) == 0 ? JNI_TRUE : JNI_FALSE;
}
