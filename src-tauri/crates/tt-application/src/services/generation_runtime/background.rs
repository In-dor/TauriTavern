use std::sync::Arc;

use tt_ports::generation_background::{
    GenerationBackgroundOutcome, GenerationBackgroundRuntime, GenerationNotice,
    GenerationProgressUpdate, GenerationTaskMeta,
};

const PROGRESS_REPORT_STEP_BYTES: u64 = 4 * 1024;

pub(crate) struct GenerationBackgroundLease {
    runtime: Option<Arc<dyn GenerationBackgroundRuntime>>,
    task_id: String,
    last_reported_units: u64,
}

impl GenerationBackgroundLease {
    #[cfg_attr(not(test), allow(dead_code))]
    pub(crate) fn start(
        runtime: Option<&Arc<dyn GenerationBackgroundRuntime>>,
        task_id: &str,
        notice: GenerationNotice,
    ) -> Self {
        Self::start_with_meta(runtime, task_id, notice, &GenerationTaskMeta::default())
    }

    pub(crate) fn start_with_meta(
        runtime: Option<&Arc<dyn GenerationBackgroundRuntime>>,
        task_id: &str,
        notice: GenerationNotice,
        meta: &GenerationTaskMeta,
    ) -> Self {
        let runtime =
            runtime.and_then(
                |runtime| match runtime.start_with_meta(task_id, notice, meta) {
                    Ok(true) => Some(runtime.clone()),
                    Ok(false) => None,
                    Err(error) => {
                        tracing::warn!(
                            task_id,
                            "Failed to protect AI generation in background: {error}"
                        );
                        None
                    }
                },
            );

        Self {
            runtime,
            task_id: task_id.to_string(),
            last_reported_units: 0,
        }
    }

    #[cfg_attr(not(test), allow(dead_code))]
    pub(crate) fn report_progress(&mut self, completed_units: u64) {
        let Some(runtime) = &self.runtime else {
            return;
        };
        if self.last_reported_units != 0
            && completed_units.saturating_sub(self.last_reported_units) < PROGRESS_REPORT_STEP_BYTES
        {
            return;
        }

        self.last_reported_units = completed_units;
        if let Err(error) = runtime.report_progress(&self.task_id, completed_units) {
            tracing::warn!(
                task_id = self.task_id,
                "Failed to report AI generation background progress: {error}"
            );
        }
    }

    pub(crate) fn report_update(&mut self, update: &GenerationProgressUpdate) {
        let Some(runtime) = &self.runtime else {
            return;
        };
        if update.completed_units > self.last_reported_units {
            self.last_reported_units = update.completed_units;
        }
        if let Err(error) = runtime.report_progress_update(&self.task_id, update) {
            tracing::warn!(
                task_id = self.task_id,
                "Failed to report AI generation background progress update: {error}"
            );
        }
    }

    pub(crate) fn complete(
        mut self,
        outcome: GenerationBackgroundOutcome,
        notify_completion: bool,
    ) {
        self.finish(outcome, notify_completion);
    }

    fn finish(&mut self, outcome: GenerationBackgroundOutcome, notify_completion: bool) {
        let Some(runtime) = self.runtime.take() else {
            return;
        };

        if let Err(error) = runtime.finish(&self.task_id, outcome, notify_completion) {
            tracing::warn!(
                task_id = self.task_id,
                "Failed to release AI generation background protection: {error}"
            );
        }
    }
}

impl Drop for GenerationBackgroundLease {
    fn drop(&mut self) {
        self.finish(GenerationBackgroundOutcome::Cancelled, false);
    }
}

#[cfg(test)]
mod tests {
    use std::sync::Mutex;

    use tt_domain::errors::DomainError;
    use tt_ports::generation_background::GenerationTaskKind;

    use super::*;

    #[derive(Default)]
    struct RecordingRuntime {
        events: Mutex<Vec<String>>,
    }

    impl GenerationBackgroundRuntime for RecordingRuntime {
        fn start(&self, task_id: &str, notice: GenerationNotice) -> Result<bool, DomainError> {
            self.events
                .lock()
                .unwrap()
                .push(format!("start:{task_id}:{notice:?}"));
            Ok(true)
        }

        fn start_with_meta(
            &self,
            task_id: &str,
            notice: GenerationNotice,
            meta: &GenerationTaskMeta,
        ) -> Result<bool, DomainError> {
            if *meta == GenerationTaskMeta::default() {
                return self.start(task_id, notice);
            }
            self.events.lock().unwrap().push(format!(
                "start_meta:{task_id}:{notice:?}:{}:{:?}",
                meta.kind.as_str(),
                meta.phase
            ));
            Ok(true)
        }

        fn report_progress(&self, task_id: &str, completed_units: u64) -> Result<(), DomainError> {
            self.events
                .lock()
                .unwrap()
                .push(format!("progress:{task_id}:{completed_units}"));
            Ok(())
        }

        fn report_progress_update(
            &self,
            task_id: &str,
            update: &GenerationProgressUpdate,
        ) -> Result<(), DomainError> {
            self.events.lock().unwrap().push(format!(
                "update:{task_id}:{:?}:{:?}:{:?}",
                update.phase, update.output_tokens, update.step
            ));
            Ok(())
        }

        fn finish(
            &self,
            task_id: &str,
            outcome: GenerationBackgroundOutcome,
            notify_completion: bool,
        ) -> Result<(), DomainError> {
            self.events
                .lock()
                .unwrap()
                .push(format!("finish:{task_id}:{outcome:?}:{notify_completion}"));
            Ok(())
        }
    }

    #[test]
    fn lease_throttles_progress_and_releases_native_runtime_once() {
        let recording = Arc::new(RecordingRuntime::default());
        let runtime: Arc<dyn GenerationBackgroundRuntime> = recording.clone();
        let mut lease = GenerationBackgroundLease::start(
            Some(&runtime),
            "request-1",
            GenerationNotice::Standard,
        );

        lease.report_progress(1);
        lease.report_progress(PROGRESS_REPORT_STEP_BYTES);
        lease.report_progress(PROGRESS_REPORT_STEP_BYTES + 1);
        lease.report_progress(PROGRESS_REPORT_STEP_BYTES * 2 + 1);

        lease.complete(GenerationBackgroundOutcome::Succeeded, true);

        assert_eq!(
            *recording.events.lock().unwrap(),
            [
                "start:request-1:Standard",
                "progress:request-1:1",
                "progress:request-1:4097",
                "progress:request-1:8193",
                "finish:request-1:Succeeded:true",
            ]
        );
    }

    #[test]
    fn lease_forwards_metadata_and_structured_updates() {
        let recording = Arc::new(RecordingRuntime::default());
        let runtime: Arc<dyn GenerationBackgroundRuntime> = recording.clone();
        let meta = GenerationTaskMeta {
            kind: GenerationTaskKind::Agent,
            title: Some("Writer".to_string()),
            model: None,
            phase: Some("thinking".to_string()),
        };
        let mut lease = GenerationBackgroundLease::start_with_meta(
            Some(&runtime),
            "run-1",
            GenerationNotice::Standard,
            &meta,
        );

        lease.report_update(&GenerationProgressUpdate {
            completed_units: 128,
            kind: Some(GenerationTaskKind::Agent),
            phase: Some("tool".to_string()),
            output_tokens: None,
            step: Some(2),
            total_steps: None,
            detail: Some("workspace.read_file".to_string()),
            title: Some("Writer".to_string()),
        });
        lease.complete(GenerationBackgroundOutcome::Succeeded, true);

        assert_eq!(
            *recording.events.lock().unwrap(),
            [
                "start_meta:run-1:Standard:agent:Some(\"thinking\")",
                "update:run-1:Some(\"tool\"):None:Some(2)",
                "finish:run-1:Succeeded:true",
            ]
        );
    }
}
