#include "app/organicmaps/sdk/Framework.hpp"
#include "app/organicmaps/sdk/core/jni_helper.hpp"

#include "geometry/screenbase.hpp"

#include <jni.h>

#include <memory>

namespace
{
// Layout shared with MapViewport.java: the mercator->pixel affine transform
// (px = x * m00 + y * m10 + m20, py = x * m01 + y * m11 + m21), then 1 if the view is in 3D perspective.
size_t constexpr kViewportSize = 7;

jdoubleArray ToJavaArray(JNIEnv * env, ScreenBase const & screen)
{
  auto const & m = screen.GtoPMatrix();
  jdouble const values[kViewportSize] = {m(0, 0), m(0, 1), m(1, 0), m(1, 1),
                                         m(2, 0), m(2, 1), screen.isPerspective() ? 1.0 : 0.0};
  jdoubleArray result = env->NewDoubleArray(kViewportSize);
  env->SetDoubleArrayRegion(result, 0, kViewportSize, values);
  return result;
}

void OnViewportChanged(std::shared_ptr<jobject> const & listener, ScreenBase const & screen)
{
  JNIEnv * env = jni::GetEnv();
  jmethodID const method = jni::GetMethodID(env, *listener, "onViewportChanged", "([D)V");
  jdoubleArray values = ToJavaArray(env, screen);
  env->CallVoidMethod(*listener, method, values);
  env->DeleteLocalRef(values);
  jni::HandleJavaException(env);
}
}  // namespace

extern "C"
{
JNIEXPORT void JNICALL Java_app_organicmaps_sdk_overlay_MapViewport_nativeSetListener(JNIEnv *, jclass,
                                                                                     jobject listener)
{
  if (listener == nullptr)
  {
    g_framework->NativeFramework()->SetViewportListener(nullptr);
    return;
  }
  g_framework->NativeFramework()->SetViewportListener(
      [ref = jni::make_global_ref(listener)](ScreenBase const & screen) { OnViewportChanged(ref, screen); });
}

JNIEXPORT jdoubleArray JNICALL Java_app_organicmaps_sdk_overlay_MapViewport_nativeGetViewport(JNIEnv * env, jclass)
{
  return ToJavaArray(env, g_framework->NativeFramework()->GetCurrentModelView());
}
}  // extern "C"
