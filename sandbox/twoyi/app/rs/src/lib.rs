// This Source Code Form is subject to the terms of the Mozilla Public
// License, v. 2.0. If a copy of the MPL was not distributed with this
// file, You can obtain one at https://mozilla.org/MPL/2.0/.
//
// Modified for the ACS Twoyi prototype:
//   * rootfs/log paths come from Java instead of /data/data/io.twoyi
//   * the guest init is spawned in its own process group and can be stopped
//   * input/uinput support removed (shell-only prototype)

use jni::sys::{jboolean, jclass, jfloat, jint, jobject, JNI_ERR, jstring};
use jni::{JNIEnv, JavaVM, NativeMethod};
use log::{debug, error, info, Level};
use ndk_sys;

use std::ffi::c_void;
use std::fs::File;
use std::process::{Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicI32, Ordering};
use std::thread;
use std::time::Duration;

use android_logger::Config;

mod renderer_bindings;

macro_rules! jni_method {
    ( $name: tt, $method:tt, $signature:expr ) => {{
        jni::NativeMethod {
            name: jni::strings::JNIString::from(stringify!($name)),
            sig: jni::strings::JNIString::from($signature),
            fn_ptr: $method as *mut c_void,
        }
    }};
}

static RENDERER_STARTED: AtomicBool = AtomicBool::new(false);
static CHILD_PID: AtomicI32 = AtomicI32::new(0);

#[no_mangle]
pub fn renderer_init(
    env: JNIEnv,
    _clz: jclass,
    surface: jobject,
    loader: jstring,
    rootfs: jstring,
    log_path: jstring,
    width: jint,
    height: jint,
    xdpi: jfloat,
    ydpi: jfloat,
    fps: jint,
) {
    debug!("renderer_init");
    let window = unsafe { ndk_sys::ANativeWindow_fromSurface(env.get_native_interface(), surface) };

    let window = match std::ptr::NonNull::new(window) {
        Some(x) => x,
        None => {
            error!("ANativeWindow_fromSurface was null!");
            return;
        }
    };

    let window = unsafe { ndk::native_window::NativeWindow::from_ptr(window) };

    let surface_width = window.width();
    let surface_height = window.height();

    let virtual_width = width;
    let virtual_height = height;

    info!(
        "renderer_init surface: {}x{}, virtual: {}x{}, fps: {}",
        surface_width, surface_height, virtual_width, virtual_height, fps
    );

    let loader_path: String = match env.get_string(loader.into()) {
        Ok(value) => value.into(),
        Err(err) => {
            error!("invalid loader path: {:?}", err);
            return;
        }
    };
    let working_dir: String = match env.get_string(rootfs.into()) {
        Ok(value) => value.into(),
        Err(err) => {
            error!("invalid rootfs path: {:?}", err);
            return;
        }
    };
    let log_file_path: String = match env.get_string(log_path.into()) {
        Ok(value) => value.into(),
        Err(err) => {
            error!("invalid log path: {:?}", err);
            return;
        }
    };

    if RENDERER_STARTED
        .compare_exchange(false, true, Ordering::Acquire, Ordering::Relaxed)
        .is_err()
    {
        let win = window.ptr().as_ptr() as *mut c_void;
        unsafe {
            renderer_bindings::setNativeWindow(win);
            renderer_bindings::resetSubWindow(
                win,
                0,
                0,
                surface_width,
                surface_height,
                virtual_width,
                virtual_height,
                1.0,
                0.0,
            );
        }
        spawn_guest(&loader_path, &working_dir, &log_file_path);
        return;
    }

    thread::spawn(move || {
        let win = window.ptr().as_ptr() as *mut c_void;
        info!("win: {:#?}", win);
        unsafe {
            renderer_bindings::startOpenGLRenderer(
                win,
                virtual_width,
                virtual_height,
                xdpi as i32,
                ydpi as i32,
                fps as i32,
            );
        }
    });

    spawn_guest(&loader_path, &working_dir, &log_file_path);
}

fn spawn_guest(loader_path: &str, working_dir: &str, log_file_path: &str) {
    if CHILD_PID.load(Ordering::SeqCst) > 0 {
        info!("guest init already running");
        return;
    }
    let outputs = match File::create(log_file_path) {
        Ok(file) => file,
        Err(err) => {
            error!("cannot create log {}: {}", log_file_path, err);
            return;
        }
    };
    let errors = match outputs.try_clone() {
        Ok(file) => file,
        Err(err) => {
            error!("cannot clone log handle: {}", err);
            return;
        }
    };

    let mut command = Command::new("./init");
    command
        .current_dir(working_dir)
        .env("TYLOADER", loader_path)
        .stdout(Stdio::from(outputs))
        .stderr(Stdio::from(errors));

    match command.spawn() {
        Ok(mut child) => {
            let pid = child.id() as i32;
            CHILD_PID.store(pid, Ordering::SeqCst);
            info!("guest init started, pid={}", pid);
            thread::spawn(move || {
                match child.wait() {
                    Ok(status) => info!("guest init exited: {:?}", status),
                    Err(err) => error!("wait guest init failed: {}", err),
                }
                CHILD_PID.store(0, Ordering::SeqCst);
            });
        }
        Err(err) => {
            error!("cannot spawn guest init: {}", err);
            CHILD_PID.store(0, Ordering::SeqCst);
        }
    }
}

#[no_mangle]
pub fn renderer_stop(_env: JNIEnv, _clz: jclass) {
    let pid = CHILD_PID.swap(0, Ordering::SeqCst);
    if pid <= 0 {
        info!("stop: no running guest init");
        return;
    }
    info!("stop: killing guest init {}", pid);
    unsafe {
        libc::kill(-pid, libc::SIGKILL);
        libc::kill(pid, libc::SIGKILL);
    }
    for _ in 0..30 {
        let alive = unsafe { libc::kill(pid, 0) } == 0;
        if !alive {
            break;
        }
        thread::sleep(Duration::from_millis(100));
    }
    info!("stop: guest init stopped");
}

#[no_mangle]
pub fn renderer_is_running(_env: JNIEnv, _clz: jclass) -> jboolean {
    let pid = CHILD_PID.load(Ordering::SeqCst);
    if pid <= 0 {
        return 0;
    }
    let alive = unsafe { libc::kill(pid, 0) } == 0;
    if alive { 1 } else { 0 }
}

#[no_mangle]
pub fn renderer_reset_window(
    env: JNIEnv,
    _clz: jclass,
    surface: jobject,
    _top: jint,
    _left: jint,
    _width: jint,
    _height: jint,
    _fb_width: jint,
    _fb_height: jint,
) {
    debug!(
        "reset_window: surface={}x{}, framebuffer={}x{}",
        _width, _height, _fb_width, _fb_height
    );
    unsafe {
        let window = ndk_sys::ANativeWindow_fromSurface(env.get_native_interface(), surface);
        renderer_bindings::resetSubWindow(
            window as *mut c_void,
            0,
            0,
            _width,
            _height,
            _fb_width,
            _fb_height,
            1.0,
            0.0,
        );
    }
}

#[no_mangle]
pub fn renderer_remove_window(env: JNIEnv, _clz: jclass, surface: jobject) {
    debug!("renderer_remove_window");
    unsafe {
        let window = ndk_sys::ANativeWindow_fromSurface(env.get_native_interface(), surface);
        renderer_bindings::removeSubWindow(window as *mut c_void);
    }
}

#[no_mangle]
pub fn handle_touch(_env: JNIEnv, _clz: jclass, _event: jobject) {
    // shell-only prototype: input forwarding intentionally not implemented.
}

#[no_mangle]
pub fn send_key_code(_env: JNIEnv, _clz: jclass, _keycode: jint) {
    // shell-only prototype: input forwarding intentionally not implemented.
}

unsafe fn register_natives(jvm: &JavaVM, class_name: &str, methods: &[NativeMethod]) -> jint {
    let env: JNIEnv = jvm.get_env().unwrap();
    let jni_version: jint = env.get_version().unwrap().into();
    debug!("JNI Version : {:#?} ", jni_version);

    let clazz = match env.find_class(class_name) {
        Ok(clazz) => clazz,
        Err(err) => {
            error!("java class not found : {:?}", err);
            return JNI_ERR;
        }
    };

    match env.register_native_methods(clazz, methods) {
        Ok(()) => {
            debug!("register_natives : succeed");
            jni_version
        }
        Err(err) => {
            error!("register_natives : failed {:?}", err);
            JNI_ERR
        }
    }
}

#[no_mangle]
#[allow(non_snake_case)]
unsafe fn JNI_OnLoad(jvm: JavaVM, _reserved: *mut c_void) -> jint {
    android_logger::init_once(
        Config::default()
            .with_min_level(Level::Info)
            .with_tag("ACS_TWOYI"),
    );

    debug!("JNI_OnLoad");

    let class_name: &str = "io/twoyi/Renderer";
    let methods = [
        jni_method!(
            init,
            renderer_init,
            "(Landroid/view/Surface;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;IIFFI)V"
        ),
        jni_method!(
            resetWindow,
            renderer_reset_window,
            "(Landroid/view/Surface;IIIIII)V"
        ),
        jni_method!(
            removeWindow,
            renderer_remove_window,
            "(Landroid/view/Surface;)V"
        ),
        jni_method!(handleTouch, handle_touch, "(Landroid/view/MotionEvent;)V"),
        jni_method!(sendKeycode, send_key_code, "(I)V"),
        jni_method!(stop, renderer_stop, "()V"),
        jni_method!(isRunning, renderer_is_running, "()Z"),
    ];
    register_natives(&jvm, class_name, methods.as_ref())
}
