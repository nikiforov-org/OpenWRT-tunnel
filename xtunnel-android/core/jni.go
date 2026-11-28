//go:build android

package main

// The native methods of org.nikiforov.xtunnel.Core; text goes both ways as UTF-8 in byte arrays:
//   byte[] start(byte[] config, int fd, byte[] dir)   "" or the error (start in core.go)
//   void   stop()
//   byte[] control(byte[] request)                    the answer (xtunnel-core's src/control and measure.go)

/*
#include <jni.h>
#include <stdlib.h>

static jsize bytes_length(JNIEnv *env, jbyteArray a) {
	return a == NULL ? 0 : (*env)->GetArrayLength(env, a);
}

static void bytes_get(JNIEnv *env, jbyteArray a, jsize n, void *p) {
	(*env)->GetByteArrayRegion(env, a, 0, n, (jbyte *)p);
}

static jbyteArray bytes_new(JNIEnv *env, const void *p, jsize n) {
	jbyteArray a = (*env)->NewByteArray(env, n);
	if (a != NULL && n > 0)
		(*env)->SetByteArrayRegion(env, a, 0, n, (const jbyte *)p);
	return a;
}
*/
import "C"

import (
	"unsafe"

	"xtunnel.local/xtunnelcore/control"
)

func fromJava(env *C.JNIEnv, a C.jbyteArray) []byte {
	n := C.bytes_length(env, a)
	if n <= 0 {
		return nil
	}
	b := make([]byte, int(n))
	C.bytes_get(env, a, n, unsafe.Pointer(&b[0]))
	return b
}

func toJava(env *C.JNIEnv, s string) C.jbyteArray {
	if len(s) == 0 {
		return C.bytes_new(env, nil, 0)
	}
	p := C.CBytes([]byte(s))
	defer C.free(p)
	return C.bytes_new(env, p, C.jsize(len(s)))
}

//export Java_org_nikiforov_xtunnel_Core_start
func Java_org_nikiforov_xtunnel_Core_start(env *C.JNIEnv, _ C.jclass, config C.jbyteArray, fd C.jint, dir C.jbyteArray) C.jbyteArray {
	return toJava(env, start(fromJava(env, config), int(fd), string(fromJava(env, dir))))
}

//export Java_org_nikiforov_xtunnel_Core_stop
func Java_org_nikiforov_xtunnel_Core_stop(env *C.JNIEnv, _ C.jclass) {
	stop()
}

//export Java_org_nikiforov_xtunnel_Core_control
func Java_org_nikiforov_xtunnel_Core_control(env *C.JNIEnv, _ C.jclass, request C.jbyteArray) C.jbyteArray {
	return toJava(env, control.Answer(string(fromJava(env, request)), current()))
}
