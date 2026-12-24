use std::sync::Arc;

use tauri::AppHandle;
use tt_ports::generation_background::GenerationBackgroundRuntime;

pub(crate) fn runtime(_app_handle: &AppHandle) -> Option<Arc<dyn GenerationBackgroundRuntime>> {
    #[cfg(target_os = "android")]
    {
        use tauri::Manager;

        let Some(state) =
            _app_handle.try_state::<Arc<AndroidGenerationBackgroundRuntime<tauri::Wry>>>()
        else {
            tracing::warn!(
                "Android generation background plugin is unavailable; generation will continue without background protection"
            );
            return None;
        };
        let runtime: Arc<dyn GenerationBackgroundRuntime> = state.inner().clone();
        Some(runtime)
    }

    #[cfg(target_os = "ios")]
    {
        Some(Arc::new(IosGenerationBackgroundRuntime::new(
            _app_handle.clone(),
        )))
    }

    // OHOS has no native generation-background adapter yet.
    #[cfg(any(desktop, target_env = "ohos"))]
    None
}

#[cfg(target_os = "android")]
mod android {
    use std::sync::{Arc, LazyLock, Mutex};

    use jni::JNIEnv;
    use jni::objects::{JClass, JString};
    use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean};
    use serde::Serialize;
    use tauri::plugin::{Builder, PluginHandle, TauriPlugin};
    use tauri::{Manager, Runtime};
    use tt_domain::errors::DomainError;
    use tt_ports::generation_background::{
        GenerationBackgroundOutcome, GenerationBackgroundRuntime, GenerationNotice,
        GenerationProgressUpdate, GenerationTaskKind, GenerationTaskMeta,
    };

    const PLUGIN_IDENTIFIER: &str = "com.tauritavern.client";

    pub(crate) type CancelCallback = Arc<dyn Fn(&str) -> bool + Send + Sync>;

    static CANCEL_CALLBACK: LazyLock<Mutex<Option<CancelCallback>>> =
        LazyLock::new(Default::default);

    pub(crate) fn register_cancel_callback(callback: CancelCallback) {
        *CANCEL_CALLBACK
            .lock()
            .expect("Android generation cancel callback lock poisoned") = Some(callback);
    }

    pub(super) fn handle_jni_cancel_task(
        mut env: JNIEnv,
        _class: JClass,
        task_id: JString,
    ) -> jboolean {
        let task_id = match env.get_string(&task_id) {
            Ok(value) => String::from(value),
            Err(error) => {
                tracing::warn!("Failed to read taskId in JNI cancelTask: {error}");
                return JNI_FALSE;
            }
        };
        let callback = CANCEL_CALLBACK
            .lock()
            .expect("Android generation cancel callback lock poisoned")
            .clone();
        let Some(callback) = callback else {
            tracing::warn!(
                task_id,
                "Android generation cancel requested before backend initialized"
            );
            return JNI_FALSE;
        };
        if callback(task_id.trim()) {
            JNI_TRUE
        } else {
            JNI_FALSE
        }
    }

    pub(crate) fn plugin<R: Runtime>() -> TauriPlugin<R> {
        Builder::new("generation-background")
            .setup(|app, api| {
                let handle = match api
                    .register_android_plugin(PLUGIN_IDENTIFIER, "AiGenerationPlugin")
                {
                    Ok(handle) => handle,
                    Err(error) => {
                        tracing::warn!(
                            "Failed to register Android generation background plugin; generation will continue without background protection: {error}"
                        );
                        return Ok(());
                    }
                };
                if !app.manage(Arc::new(AndroidGenerationBackgroundRuntime { handle })) {
                    tracing::warn!("Android generation background runtime is already managed");
                }
                Ok(())
            })
            .build()
    }

    pub(super) struct AndroidGenerationBackgroundRuntime<R: Runtime> {
        handle: PluginHandle<R>,
    }

    #[derive(Serialize)]
    #[serde(rename_all = "camelCase")]
    struct StartArgs<'a> {
        task_id: &'a str,
        kind: &'static str,
        #[serde(skip_serializing_if = "Option::is_none")]
        title: Option<&'a str>,
        #[serde(skip_serializing_if = "Option::is_none")]
        model: Option<&'a str>,
        #[serde(skip_serializing_if = "Option::is_none")]
        phase: Option<&'a str>,
    }

    #[derive(Serialize)]
    #[serde(rename_all = "camelCase")]
    struct ProgressArgs<'a> {
        task_id: &'a str,
        #[serde(skip_serializing_if = "Option::is_none")]
        kind: Option<&'static str>,
        #[serde(skip_serializing_if = "Option::is_none")]
        phase: Option<&'a str>,
        output_tokens: i64,
        step: i32,
        total_steps: i32,
        #[serde(skip_serializing_if = "Option::is_none")]
        detail: Option<&'a str>,
        #[serde(skip_serializing_if = "Option::is_none")]
        title: Option<&'a str>,
    }

    #[derive(Serialize)]
    #[serde(rename_all = "camelCase")]
    struct FinishArgs<'a> {
        task_id: &'a str,
        outcome: &'static str,
        status_code: u16,
        notify_completion: bool,
    }

    impl<R: Runtime> GenerationBackgroundRuntime for AndroidGenerationBackgroundRuntime<R> {
        fn shows_progress_ui(&self) -> bool {
            true
        }

        fn start(&self, task_id: &str, notice: GenerationNotice) -> Result<bool, DomainError> {
            self.start_with_meta(task_id, notice, &GenerationTaskMeta::default())
        }

        fn start_with_meta(
            &self,
            task_id: &str,
            notice: GenerationNotice,
            meta: &GenerationTaskMeta,
        ) -> Result<bool, DomainError> {
            if notice == GenerationNotice::Off {
                return Ok(false);
            }
            self.handle
                .run_mobile_plugin::<()>(
                    "start",
                    StartArgs {
                        task_id,
                        kind: meta.kind.as_str(),
                        title: meta.title.as_deref(),
                        model: meta.model.as_deref(),
                        phase: meta.phase.as_deref(),
                    },
                )
                .map_err(|error| {
                    DomainError::InternalError(format!(
                        "Failed to start Android generation foreground service: {error}"
                    ))
                })?;
            Ok(true)
        }

        fn report_progress_update(
            &self,
            task_id: &str,
            update: &GenerationProgressUpdate,
        ) -> Result<(), DomainError> {
            self.handle
                .run_mobile_plugin::<()>(
                    "progress",
                    ProgressArgs {
                        task_id,
                        kind: update.kind.map(GenerationTaskKind::as_str),
                        phase: update.phase.as_deref(),
                        output_tokens: update
                            .output_tokens
                            .map(|value| value.min(i64::MAX as u64) as i64)
                            .unwrap_or(-1),
                        step: update
                            .step
                            .map(|value| value.min(i32::MAX as u32) as i32)
                            .unwrap_or(-1),
                        total_steps: update
                            .total_steps
                            .map(|value| value.min(i32::MAX as u32) as i32)
                            .unwrap_or(-1),
                        detail: update.detail.as_deref(),
                        title: update.title.as_deref(),
                    },
                )
                .map_err(|error| {
                    DomainError::InternalError(format!(
                        "Failed to update Android generation foreground service progress: {error}"
                    ))
                })
        }

        fn finish(
            &self,
            task_id: &str,
            outcome: GenerationBackgroundOutcome,
            notify_completion: bool,
        ) -> Result<(), DomainError> {
            let (outcome, status_code) = match outcome {
                GenerationBackgroundOutcome::Succeeded => ("succeeded", 0),
                GenerationBackgroundOutcome::Failed { status_code } => {
                    ("failed", status_code.unwrap_or_default())
                }
                GenerationBackgroundOutcome::Cancelled => ("cancelled", 0),
            };
            self.handle
                .run_mobile_plugin::<()>(
                    "finish",
                    FinishArgs {
                        task_id,
                        outcome,
                        status_code,
                        notify_completion,
                    },
                )
                .map_err(|error| {
                    DomainError::InternalError(format!(
                        "Failed to finish Android generation foreground service: {error}"
                    ))
                })
        }
    }
}

#[cfg(target_os = "android")]
use android::AndroidGenerationBackgroundRuntime;
#[cfg(target_os = "android")]
pub(crate) use android::{plugin, register_cancel_callback};

#[cfg(target_os = "android")]
#[unsafe(no_mangle)]
pub extern "system" fn Java_com_tauritavern_client_AiGenerationNativeBridge_cancelTask(
    env: jni::JNIEnv,
    class: jni::objects::JClass,
    task_id: jni::objects::JString,
) -> jni::sys::jboolean {
    android::handle_jni_cancel_task(env, class, task_id)
}

#[cfg(target_os = "ios")]
mod ios {
    use std::cell::RefCell;
    use std::collections::HashMap;
    use std::ptr::NonNull;
    use std::sync::{Arc, Mutex};

    use block2::RcBlock;
    use dispatch2::DispatchQueue;
    use objc2::rc::Retained;
    use objc2::runtime::AnyClass;
    use objc2::{AnyThread, MainThreadMarker};
    use objc2_background_tasks::{
        BGContinuedProcessingTask, BGContinuedProcessingTaskRequest,
        BGContinuedProcessingTaskRequestSubmissionStrategy, BGTask, BGTaskScheduler,
    };
    use objc2_foundation::{NSProgressReporting, NSString};
    use objc2_ui_kit::{UIApplication, UIBackgroundTaskIdentifier, UIBackgroundTaskInvalid};
    use tauri::AppHandle;
    use tauri_plugin_notification::{NotificationExt, PermissionState};
    use tt_domain::errors::DomainError;
    use tt_ports::generation_background::{
        GenerationBackgroundOutcome, GenerationBackgroundRuntime, GenerationNotice,
    };

    const CONTINUED_TASK_PREFIX: &str = "com.tauritavern.client.ai-generation";

    thread_local! {
        static CONTINUED_TASKS: RefCell<HashMap<String, Retained<BGContinuedProcessingTask>>> =
            RefCell::new(HashMap::new());
    }

    struct ContinuedTaskState {
        identifier: String,
        completed_units: u64,
    }

    pub(super) struct IosGenerationBackgroundRuntime {
        app_handle: AppHandle,
        legacy_tasks: Arc<Mutex<HashMap<String, UIBackgroundTaskIdentifier>>>,
        continued_tasks: Arc<Mutex<HashMap<String, ContinuedTaskState>>>,
    }

    impl IosGenerationBackgroundRuntime {
        pub(super) fn new(app_handle: AppHandle) -> Self {
            Self {
                app_handle,
                legacy_tasks: Arc::new(Mutex::new(HashMap::new())),
                continued_tasks: Arc::new(Mutex::new(HashMap::new())),
            }
        }

        fn notifications_granted(&self) -> bool {
            match self.app_handle.notification().permission_state() {
                Ok(state) => matches!(state, PermissionState::Granted),
                Err(error) => {
                    tracing::warn!("Failed to read iOS notification permission: {error}");
                    false
                }
            }
        }

        fn start_legacy(&self, task_id: &str) -> Result<(), DomainError> {
            let task_id = task_id.to_string();
            let active = self.legacy_tasks.clone();

            self.app_handle
                .run_on_main_thread(move || {
                    let marker = MainThreadMarker::new().expect("running on the iOS main thread");
                    let application = UIApplication::sharedApplication(marker);
                    let expiration_task_id = task_id.clone();
                    let expiration_active = active.clone();
                    let expiration_handler: RcBlock<dyn Fn()> = RcBlock::new(move || {
                        let identifier = expiration_active
                            .lock()
                            .expect("iOS background task mutex poisoned")
                            .remove(&expiration_task_id);
                        if let Some(identifier) = identifier {
                            let marker = MainThreadMarker::new()
                                .expect("iOS expiration handler runs on the main thread");
                            UIApplication::sharedApplication(marker).endBackgroundTask(identifier);
                            tracing::warn!(
                                task_id = expiration_task_id,
                                "iOS background protection expired; generation will continue if the app remains runnable"
                            );
                        }
                    });
                    let name = NSString::from_str("AI generation");
                    let identifier = application.beginBackgroundTaskWithName_expirationHandler(
                        Some(&name),
                        Some(&expiration_handler),
                    );

                    if identifier == unsafe { UIBackgroundTaskInvalid } {
                        tracing::warn!(
                            task_id,
                            "iOS refused the AI generation background task; generation will continue without background protection"
                        );
                        return;
                    }
                    if let Some(previous) = active
                        .lock()
                        .expect("iOS background task mutex poisoned")
                        .insert(task_id, identifier)
                    {
                        application.endBackgroundTask(previous);
                    }
                })
                .map_err(|error| {
                    DomainError::InternalError(format!(
                        "Failed to dispatch iOS generation background task: {error}"
                    ))
                })
        }

        fn start_continued(&self, task_id: &str) -> Result<(), DomainError> {
            let task_id = task_id.to_string();
            let identifier = format!("{CONTINUED_TASK_PREFIX}.{}", uuid::Uuid::new_v4());
            let active = self.continued_tasks.clone();

            self.app_handle
                .run_on_main_thread(move || {
                    let scheduler = unsafe { BGTaskScheduler::sharedScheduler() };
                    let identifier_string = NSString::from_str(&identifier);
                    let launch_task_id = task_id.clone();
                    let launch_active = Arc::downgrade(&active);
                    let launch_handler: RcBlock<dyn Fn(NonNull<BGTask>)> =
                        RcBlock::new(move |raw_task: NonNull<BGTask>| {
                            let task = unsafe { Retained::retain(raw_task.as_ptr()) }
                                .expect("BGTaskScheduler supplied a null task")
                                .downcast::<BGContinuedProcessingTask>()
                                .expect("BGTaskScheduler supplied the wrong task type");
                            let Some(active) = launch_active.upgrade() else {
                                unsafe { task.setTaskCompletedWithSuccess(false) };
                                return;
                            };
                            let completed_units = active
                                .lock()
                                .expect("iOS continued task mutex poisoned")
                                .get(&launch_task_id)
                                .map(|state| state.completed_units);
                            let Some(completed_units) = completed_units else {
                                unsafe { task.setTaskCompletedWithSuccess(false) };
                                return;
                            };

                            let progress = task.progress();
                            progress.setTotalUnitCount(-1);
                            progress.setCompletedUnitCount(to_progress_units(completed_units));

                            let expiration_task = task.clone();
                            let expiration_task_id = launch_task_id.clone();
                            let expiration_active = Arc::downgrade(&active);
                            let expiration_handler: RcBlock<dyn Fn()> = RcBlock::new(move || {
                                if let Some(active) = expiration_active.upgrade() {
                                    active
                                        .lock()
                                        .expect("iOS continued task mutex poisoned")
                                        .remove(&expiration_task_id);
                                }
                                CONTINUED_TASKS.with(|tasks| {
                                    tasks.borrow_mut().remove(&expiration_task_id);
                                });
                                unsafe { expiration_task.setTaskCompletedWithSuccess(false) };
                                tracing::warn!(
                                    task_id = expiration_task_id,
                                    "iOS continued background protection expired; generation will continue if the app remains runnable"
                                );
                            });
                            unsafe { task.setExpirationHandler(Some(&expiration_handler)) };
                            CONTINUED_TASKS.with(|tasks| {
                                tasks.borrow_mut().insert(launch_task_id.clone(), task);
                            });
                        });

                    let registered = unsafe {
                        scheduler.registerForTaskWithIdentifier_usingQueue_launchHandler(
                            &identifier_string,
                            Some(DispatchQueue::main()),
                            &launch_handler,
                        )
                    };
                    if !registered {
                        tracing::warn!(
                            task_id,
                            "iOS rejected the AI generation continued task identifier; generation will continue without background protection"
                        );
                        return;
                    }

                    active
                        .lock()
                        .expect("iOS continued task mutex poisoned")
                        .insert(
                            task_id.clone(),
                            ContinuedTaskState {
                                identifier: identifier.clone(),
                                completed_units: 0,
                            },
                        );

                    let title = NSString::from_str("Preparing a reply");
                    let subtitle = NSString::from_str("This may take a moment");
                    let request = unsafe {
                        BGContinuedProcessingTaskRequest::initWithIdentifier_title_subtitle(
                            BGContinuedProcessingTaskRequest::alloc(),
                            &identifier_string,
                            &title,
                            &subtitle,
                        )
                    };
                    unsafe {
                        request.setStrategy(
                            BGContinuedProcessingTaskRequestSubmissionStrategy::Fail,
                        )
                    };
                    if let Err(error) = unsafe { scheduler.submitTaskRequest_error(&request) } {
                        active
                            .lock()
                            .expect("iOS continued task mutex poisoned")
                            .remove(&task_id);
                        tracing::warn!(
                            task_id,
                            "iOS refused the AI generation continued task; generation will continue without background protection: {error:?}"
                        );
                    }
                })
                .map_err(|error| {
                    DomainError::InternalError(format!(
                        "Failed to dispatch iOS continued background task: {error}"
                    ))
                })
        }
    }

    impl GenerationBackgroundRuntime for IosGenerationBackgroundRuntime {
        fn shows_progress_ui(&self) -> bool {
            AnyClass::get(c"BGContinuedProcessingTaskRequest").is_some()
        }

        fn start(&self, task_id: &str, notice: GenerationNotice) -> Result<bool, DomainError> {
            let use_continued = notice == GenerationNotice::Standard
                && self.shows_progress_ui()
                && self.notifications_granted();
            if use_continued {
                self.start_continued(task_id)?;
            } else {
                self.start_legacy(task_id)?;
            }
            Ok(true)
        }

        fn report_progress(&self, task_id: &str, completed_units: u64) -> Result<(), DomainError> {
            let task_id = task_id.to_string();
            let active = self.continued_tasks.clone();
            let mut tasks = active.lock().expect("iOS continued task mutex poisoned");
            let Some(state) = tasks.get_mut(&task_id) else {
                return Ok(());
            };
            state.completed_units = completed_units;
            drop(tasks);

            self.app_handle
                .run_on_main_thread(move || {
                    CONTINUED_TASKS.with(|tasks| {
                        if let Some(task) = tasks.borrow().get(&task_id) {
                            task.progress()
                                .setCompletedUnitCount(to_progress_units(completed_units));
                        }
                    });
                })
                .map_err(|error| {
                    DomainError::InternalError(format!(
                        "Failed to dispatch iOS continued task progress: {error}"
                    ))
                })
        }

        fn finish(
            &self,
            task_id: &str,
            outcome: GenerationBackgroundOutcome,
            _notify_completion: bool,
        ) -> Result<(), DomainError> {
            let task_id = task_id.to_string();
            let legacy_tasks = self.legacy_tasks.clone();
            let continued_tasks = self.continued_tasks.clone();
            let succeeded = matches!(outcome, GenerationBackgroundOutcome::Succeeded);
            self.app_handle
                .run_on_main_thread(move || {
                    let legacy_identifier = legacy_tasks
                        .lock()
                        .expect("iOS background task mutex poisoned")
                        .remove(&task_id);
                    if let Some(identifier) = legacy_identifier {
                        let marker =
                            MainThreadMarker::new().expect("running on the iOS main thread");
                        UIApplication::sharedApplication(marker).endBackgroundTask(identifier);
                        return;
                    }

                    let continued = continued_tasks
                        .lock()
                        .expect("iOS continued task mutex poisoned")
                        .remove(&task_id);
                    let Some(continued) = continued else {
                        return;
                    };
                    let task = CONTINUED_TASKS.with(|tasks| tasks.borrow_mut().remove(&task_id));
                    if let Some(task) = task {
                        complete_continued_task(&task, succeeded);
                    } else {
                        unsafe {
                            BGTaskScheduler::sharedScheduler().cancelTaskRequestWithIdentifier(
                                &NSString::from_str(&continued.identifier),
                            )
                        };
                    }
                })
                .map_err(|error| {
                    DomainError::InternalError(format!(
                        "Failed to end iOS generation background task: {error}"
                    ))
                })
        }
    }

    fn to_progress_units(units: u64) -> i64 {
        units.min(i64::MAX as u64) as i64
    }

    fn complete_continued_task(task: &BGContinuedProcessingTask, succeeded: bool) {
        if succeeded {
            let progress = task.progress();
            let total = progress.completedUnitCount().max(1);
            progress.setTotalUnitCount(total);
            progress.setCompletedUnitCount(total);
        }
        unsafe { task.setTaskCompletedWithSuccess(succeeded) };
    }
}

#[cfg(target_os = "ios")]
use ios::IosGenerationBackgroundRuntime;
