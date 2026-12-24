use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;
use std::sync::atomic::{AtomicBool, Ordering};
use std::time::{Duration, Instant};

use serde_json::{Map, Value};
use tokio::sync::watch;
use tt_domain::errors::DomainError;
use tt_ports::generation_background::{
    GenerationBackgroundOutcome, GenerationBackgroundRuntime, GenerationNotice,
    GenerationProgressUpdate, GenerationTaskKind, GenerationTaskMeta,
};
use tt_ports::generation_stream::{GenerationCancelReceiver, GenerationStreamSender};

use crate::dto::generation_stream_dto::GenerationStreamReadResultDto;
use crate::errors::ApplicationError;
use crate::services::request_cancellation::CancellationRegistry;
pub use crate::services::request_cancellation::RegisteredRequest;

mod background;
mod stream_session;

pub(crate) use self::background::GenerationBackgroundLease;
use self::stream_session::{StreamAppendOutcome, StreamSessionRegistry};

pub type InterruptCleanup = Pin<Box<dyn Future<Output = ()> + Send>>;

const STREAM_PROGRESS_THROTTLE: Duration = Duration::from_millis(1500);
const STREAM_PROGRESS_BYTE_STEP: u64 = 4 * 1024;

pub struct GenerationRuntime {
    background: Option<Arc<dyn GenerationBackgroundRuntime>>,
    notifications_enabled: AtomicBool,
    streams: StreamSessionRegistry,
    requests: CancellationRegistry,
}

impl GenerationRuntime {
    pub fn new(
        background: Option<Arc<dyn GenerationBackgroundRuntime>>,
        notifications_enabled: bool,
    ) -> Self {
        Self {
            background,
            notifications_enabled: AtomicBool::new(notifications_enabled),
            streams: StreamSessionRegistry::default(),
            requests: CancellationRegistry::default(),
        }
    }

    pub fn notifications_enabled(&self) -> bool {
        self.notifications_enabled.load(Ordering::Relaxed)
    }

    pub fn set_notifications_enabled(&self, enabled: bool) {
        self.notifications_enabled.store(enabled, Ordering::Relaxed);
    }

    pub fn background_shows_progress_ui(&self) -> bool {
        self.background
            .as_ref()
            .is_some_and(|background| background.shows_progress_ui())
    }

    fn notice(&self, quiet: bool) -> GenerationNotice {
        match (self.notifications_enabled(), quiet) {
            (false, _) => GenerationNotice::Off,
            (true, true) => GenerationNotice::Quiet,
            (true, false) => GenerationNotice::Standard,
        }
    }

    pub(crate) fn notifies_completion(&self, quiet: bool) -> bool {
        self.notice(quiet) == GenerationNotice::Standard
    }

    pub(crate) fn acquire_background_lease(
        &self,
        task_id: &str,
        quiet: bool,
        meta: &GenerationTaskMeta,
    ) -> GenerationBackgroundLease {
        GenerationBackgroundLease::start_with_meta(
            self.background.as_ref(),
            task_id,
            self.notice(quiet),
            meta,
        )
    }

    pub fn force_finish_background(&self, task_id: &str) {
        if let Some(background) = &self.background
            && let Err(error) =
                background.finish(task_id, GenerationBackgroundOutcome::Cancelled, false)
        {
            tracing::warn!(
                task_id,
                "Failed to force-finish stale AI generation background notification: {error}"
            );
        }
    }

    pub fn register_request(
        &self,
        request_id: &str,
    ) -> Result<RegisteredRequest<'_>, ApplicationError> {
        self.requests.register(request_id)
    }

    pub async fn run_request<T>(
        &self,
        request: RegisteredRequest<'_>,
        quiet: bool,
        on_interrupt: Option<InterruptCleanup>,
        generation: impl Future<Output = Result<T, ApplicationError>>,
    ) -> Result<T, ApplicationError> {
        self.run_request_with_meta(
            request,
            quiet,
            GenerationTaskMeta::default(),
            on_interrupt,
            generation,
        )
        .await
    }

    pub async fn run_request_with_meta<T>(
        &self,
        request: RegisteredRequest<'_>,
        quiet: bool,
        meta: GenerationTaskMeta,
        on_interrupt: Option<InterruptCleanup>,
        generation: impl Future<Output = Result<T, ApplicationError>>,
    ) -> Result<T, ApplicationError> {
        if request.is_cancelled() {
            return Err(DomainError::generation_cancelled_by_user().into());
        }

        let background = self.acquire_background_lease(request.id(), quiet, &meta);
        let result = until_cancelled(generation, request.receiver()).await;
        drop(request);
        clean_up_if_interrupted(&result, on_interrupt).await;
        background.complete(background_outcome(&result), self.notifies_completion(quiet));
        result
    }

    pub fn cancel_request(&self, request_id: &str) -> bool {
        self.requests.cancel(request_id)
    }

    /// `generate` sends the upstream stream events and returns when the upstream stream ends.
    pub async fn start_stream<F, Fut>(
        self: &Arc<Self>,
        stream_id: String,
        quiet: bool,
        on_interrupt: Option<InterruptCleanup>,
        generate: F,
    ) -> Result<(), ApplicationError>
    where
        F: FnOnce(GenerationStreamSender, GenerationCancelReceiver) -> Fut + Send + 'static,
        Fut: Future<Output = Result<(), ApplicationError>> + Send + 'static,
    {
        self.start_stream_with_meta(
            stream_id,
            quiet,
            GenerationTaskMeta::default(),
            on_interrupt,
            generate,
        )
        .await
    }

    pub async fn start_stream_with_meta<F, Fut>(
        self: &Arc<Self>,
        stream_id: String,
        quiet: bool,
        meta: GenerationTaskMeta,
        on_interrupt: Option<InterruptCleanup>,
        generate: F,
    ) -> Result<(), ApplicationError>
    where
        F: FnOnce(GenerationStreamSender, GenerationCancelReceiver) -> Fut + Send + 'static,
        Fut: Future<Output = Result<(), ApplicationError>> + Send + 'static,
    {
        let cancel = self.streams.register(&stream_id).await?;
        let background = self.acquire_background_lease(&stream_id, quiet, &meta);
        let kind = meta.kind;
        let runtime = self.clone();
        tokio::spawn(async move {
            runtime
                .run_stream(
                    stream_id,
                    quiet,
                    kind,
                    generate,
                    cancel,
                    background,
                    on_interrupt,
                )
                .await;
        });
        Ok(())
    }

    pub async fn read_stream(
        &self,
        stream_id: &str,
        after_seq: u64,
    ) -> Result<GenerationStreamReadResultDto, ApplicationError> {
        self.streams.read(stream_id, after_seq).await
    }

    pub async fn close_stream(&self, stream_id: &str) -> bool {
        self.streams.close(stream_id).await
    }

    pub async fn close_all_streams(&self) -> usize {
        self.streams.close_all().await
    }

    #[expect(
        clippy::too_many_arguments,
        reason = "internal stream runner keeps cancellation, lease, kind, and cleanup explicit"
    )]
    async fn run_stream<F, Fut>(
        self: Arc<Self>,
        stream_id: String,
        quiet: bool,
        kind: GenerationTaskKind,
        generate: F,
        mut lifecycle_cancel: watch::Receiver<bool>,
        mut background: GenerationBackgroundLease,
        on_interrupt: Option<InterruptCleanup>,
    ) where
        F: FnOnce(GenerationStreamSender, GenerationCancelReceiver) -> Fut,
        Fut: Future<Output = Result<(), ApplicationError>> + Send + 'static,
    {
        let (sender, mut receiver) = tokio::sync::mpsc::unbounded_channel::<String>();
        let (stop_provider, provider_cancel) = watch::channel(false);
        let generation_task = tokio::spawn(generate(sender, provider_cancel));
        let mut tracker = StreamProgressTracker::new(kind);

        let result = loop {
            let chunk = tokio::select! {
                chunk = receiver.recv() => chunk,
                Ok(_) = lifecycle_cancel.wait_for(|cancelled| *cancelled) => {
                    generation_task.abort();
                    break Err(DomainError::generation_cancelled_by_user().into());
                }
            };
            let Some(chunk) = chunk else {
                break match generation_task.await {
                    Ok(result) => result,
                    Err(error) => Err(ApplicationError::InternalError(format!(
                        "Streaming task join failed: {error}"
                    ))),
                };
            };

            if chunk.is_empty() {
                continue;
            }

            if let Some(update) = tracker.observe_chunk(&chunk, Instant::now()) {
                background.report_update(&update);
            }

            match self.streams.append(&stream_id, chunk).await {
                Ok(StreamAppendOutcome::Appended) => {}
                Ok(StreamAppendOutcome::ProviderDone) => {
                    finish_provider_after_done(&stream_id, stop_provider, generation_task).await;
                    break Ok(());
                }
                Ok(StreamAppendOutcome::SessionClosed) => {
                    generation_task.abort();
                    break Err(DomainError::generation_cancelled_by_user().into());
                }
                Err(error) => {
                    generation_task.abort();
                    break Err(error);
                }
            }
        };

        clean_up_if_interrupted(&result, on_interrupt).await;
        let outcome = background_outcome(&result);
        match result {
            Ok(()) => self.streams.finish(&stream_id).await,
            Err(error) => self.streams.fail(&stream_id, error).await,
        }
        background.complete(outcome, self.notifies_completion(quiet));
    }
}

struct StreamProgressTracker {
    kind: GenerationTaskKind,
    received_bytes: u64,
    last_reported_bytes: u64,
    cjk_chars: u64,
    other_chars: u64,
    phase: Option<&'static str>,
    last_reported_phase: Option<&'static str>,
    last_reported_tokens: u64,
    last_reported_at: Option<Instant>,
}

impl StreamProgressTracker {
    fn new(kind: GenerationTaskKind) -> Self {
        Self {
            kind,
            received_bytes: 0,
            last_reported_bytes: 0,
            cjk_chars: 0,
            other_chars: 0,
            phase: None,
            last_reported_phase: None,
            last_reported_tokens: 0,
            last_reported_at: None,
        }
    }

    fn estimated_tokens(&self) -> u64 {
        self.cjk_chars.saturating_add(self.other_chars.div_ceil(4))
    }

    fn observe_chunk(&mut self, chunk: &str, now: Instant) -> Option<GenerationProgressUpdate> {
        self.received_bytes = self.received_bytes.saturating_add(chunk.len() as u64);

        let trimmed = chunk.trim();
        if trimmed != "[DONE]" && trimmed.starts_with('{') {
            let delta = extract_stream_chunk_delta(trimmed);
            if !delta.reasoning.is_empty() {
                self.add_text(&delta.reasoning);
                if self.phase != Some("generating") {
                    self.phase = Some("thinking");
                }
            }
            if !delta.content.is_empty() {
                self.add_text(&delta.content);
                self.phase = Some("generating");
            }
        }

        let tokens = self.estimated_tokens();
        let phase_changed = self.phase.is_some() && self.phase != self.last_reported_phase;
        let byte_step_reached = self.last_reported_bytes == 0
            || self.received_bytes.saturating_sub(self.last_reported_bytes)
                >= STREAM_PROGRESS_BYTE_STEP;
        let throttle_elapsed = self
            .last_reported_at
            .is_none_or(|last| now.saturating_duration_since(last) >= STREAM_PROGRESS_THROTTLE);
        let token_progressed = tokens > self.last_reported_tokens;

        let should_report =
            phase_changed || byte_step_reached || (throttle_elapsed && token_progressed);
        if !should_report {
            return None;
        }

        self.last_reported_bytes = self.received_bytes;
        self.last_reported_phase = self.phase;
        self.last_reported_tokens = self.last_reported_tokens.max(tokens);
        self.last_reported_at = Some(now);

        Some(GenerationProgressUpdate {
            completed_units: self.received_bytes,
            kind: Some(self.kind),
            phase: self.phase.map(str::to_string),
            output_tokens: (self.last_reported_tokens > 0).then_some(self.last_reported_tokens),
            ..Default::default()
        })
    }

    fn add_text(&mut self, text: &str) {
        for ch in text.chars() {
            if is_cjk_or_wide(ch) {
                self.cjk_chars = self.cjk_chars.saturating_add(1);
            } else {
                self.other_chars = self.other_chars.saturating_add(1);
            }
        }
    }
}

#[derive(Default)]
struct StreamChunkDelta {
    reasoning: String,
    content: String,
}

fn extract_stream_chunk_delta(chunk: &str) -> StreamChunkDelta {
    let Ok(parsed) = serde_json::from_str::<Value>(chunk) else {
        return StreamChunkDelta::default();
    };
    let mut delta = StreamChunkDelta::default();

    // OpenAI / DeepSeek / OpenRouter / compatible chat & text completions
    if let Some(choice) = parsed
        .get("choices")
        .and_then(Value::as_array)
        .and_then(|c| c.first())
    {
        if let Some(obj) = choice.get("delta").and_then(Value::as_object) {
            if let Some(text) = obj
                .get("reasoning_content")
                .or_else(|| obj.get("reasoning"))
                .and_then(Value::as_str)
            {
                delta.reasoning.push_str(text);
            }
            if let Some(text) = obj.get("content").and_then(Value::as_str) {
                delta.content.push_str(text);
            }
        }
        if let Some(text) = choice.get("text").and_then(Value::as_str) {
            delta.content.push_str(text);
        }
    }

    // Anthropic Messages SSE (`content_block_delta`)
    if let Some(obj) = parsed.get("delta").and_then(Value::as_object) {
        if let Some(text) = obj.get("thinking").and_then(Value::as_str) {
            delta.reasoning.push_str(text);
        }
        if let Some(text) = obj.get("text").and_then(Value::as_str) {
            delta.content.push_str(text);
        }
        // Cohere v2 content-delta
        if let Some(text) = obj
            .get("message")
            .and_then(|m| m.get("content"))
            .and_then(|c| c.get("text"))
            .and_then(Value::as_str)
        {
            delta.content.push_str(text);
        }
    }

    // Google Gemini / Vertex AI SSE
    if let Some(parts) = parsed
        .get("candidates")
        .and_then(Value::as_array)
        .and_then(|c| c.first())
        .and_then(|c| c.get("content"))
        .and_then(|c| c.get("parts"))
        .and_then(Value::as_array)
    {
        for part in parts {
            let Some(text) = part.get("text").and_then(Value::as_str) else {
                continue;
            };
            if part.get("thought").and_then(Value::as_bool) == Some(true) {
                delta.reasoning.push_str(text);
            } else {
                delta.content.push_str(text);
            }
        }
    }

    // Fallback: llama.cpp / generic text completion / Horde
    if delta.content.is_empty() && delta.reasoning.is_empty() {
        if let Some(text) = parsed
            .get("content")
            .or_else(|| parsed.get("text"))
            .and_then(Value::as_str)
        {
            delta.content.push_str(text);
        } else if let Some(text) = parsed
            .get("generations")
            .and_then(Value::as_array)
            .and_then(|g| g.first())
            .and_then(|g| g.get("text"))
            .and_then(Value::as_str)
        {
            delta.content.push_str(text);
        }
    }

    delta
}

fn is_cjk_or_wide(ch: char) -> bool {
    matches!(
        ch as u32,
        0x3000..=0x303F
            | 0x3040..=0x30FF
            | 0x3400..=0x4DBF
            | 0x4E00..=0x9FFF
            | 0xAC00..=0xD7AF
            | 0xF900..=0xFAFF
            | 0xFF00..=0xFFEF
    )
}

pub(crate) fn is_quiet(payload: &Map<String, Value>) -> bool {
    payload
        .get("type")
        .and_then(Value::as_str)
        .is_some_and(|value| value.trim().eq_ignore_ascii_case("quiet"))
}

pub(crate) async fn until_cancelled<T>(
    generation: impl Future<Output = Result<T, ApplicationError>>,
    mut cancel: GenerationCancelReceiver,
) -> Result<T, ApplicationError> {
    tokio::select! {
        result = generation => result,
        Ok(_) = cancel.wait_for(|cancelled| *cancelled) => {
            Err(DomainError::generation_cancelled_by_user().into())
        }
    }
}

async fn clean_up_if_interrupted<T>(
    result: &Result<T, ApplicationError>,
    on_interrupt: Option<InterruptCleanup>,
) {
    if let (Err(ApplicationError::Cancelled(_)), Some(cleanup)) = (result, on_interrupt) {
        cleanup.await;
    }
}

async fn finish_provider_after_done(
    stream_id: &str,
    stop_provider: watch::Sender<bool>,
    generation_task: tokio::task::JoinHandle<Result<(), ApplicationError>>,
) {
    let _ = stop_provider.send(true);
    match generation_task.await {
        Ok(Ok(())) => {}
        Ok(Err(error)) => tracing::error!(
            stream_id,
            "Provider stream cleanup failed after completion: {error}"
        ),
        Err(error) => tracing::error!(
            stream_id,
            "Provider stream cleanup task failed after completion: {error}"
        ),
    }
}

pub(crate) fn background_outcome<T>(
    result: &Result<T, ApplicationError>,
) -> GenerationBackgroundOutcome {
    match result {
        Ok(_) => GenerationBackgroundOutcome::Succeeded,
        Err(ApplicationError::Cancelled(_)) => GenerationBackgroundOutcome::Cancelled,
        Err(ApplicationError::RateLimited(_)) => GenerationBackgroundOutcome::Failed {
            status_code: Some(429),
        },
        Err(_) => GenerationBackgroundOutcome::Failed { status_code: None },
    }
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};

    use super::*;

    #[tokio::test]
    async fn provider_done_waits_for_provider_cleanup() {
        let (stop_provider, mut provider_cancel) = watch::channel(false);
        let cleaned_up = Arc::new(AtomicBool::new(false));
        let generation_task = tokio::spawn({
            let cleaned_up = cleaned_up.clone();
            async move {
                provider_cancel.changed().await.unwrap();
                cleaned_up.store(true, Ordering::SeqCst);
                Ok::<(), ApplicationError>(())
            }
        });

        finish_provider_after_done("stream-1", stop_provider, generation_task).await;

        assert!(cleaned_up.load(Ordering::SeqCst));
    }

    #[tokio::test]
    async fn until_cancelled_observes_already_cancelled_receiver_and_ignores_dropped_sender() {
        let (sender, mut initial) = watch::channel(false);
        sender.send(true).unwrap();
        let _ = initial.borrow_and_update();
        let cloned = initial.clone();

        let cancelled = until_cancelled(
            std::future::pending::<Result<(), ApplicationError>>(),
            cloned,
        )
        .await;
        assert!(matches!(cancelled, Err(ApplicationError::Cancelled(_))));

        let (sender, cancel) = watch::channel(false);
        drop(sender);
        let completed = until_cancelled(
            async {
                tokio::task::yield_now().await;
                Ok::<_, ApplicationError>(42)
            },
            cancel,
        )
        .await;
        assert_eq!(completed.unwrap(), 42);
    }

    #[tokio::test]
    async fn a_request_id_is_taken_until_its_run_ends_or_is_dropped() {
        let runtime = GenerationRuntime::new(None, true);
        let request = runtime.register_request("req").unwrap();
        assert!(matches!(
            runtime.register_request("req"),
            Err(ApplicationError::Conflict(_))
        ));

        let (entered_tx, entered_rx) = tokio::sync::oneshot::channel();
        {
            let run = runtime.run_request(request, false, None, async move {
                let _ = entered_tx.send(());
                std::future::pending::<Result<(), ApplicationError>>().await
            });
            tokio::select! {
                _ = run => panic!("pending generation should not resolve"),
                _ = entered_rx => {}
            }
        }

        let request = runtime.register_request("req").unwrap();
        runtime
            .run_request(request, false, None, async {
                Ok::<_, ApplicationError>(())
            })
            .await
            .unwrap();
        assert!(runtime.register_request("req").is_ok());
    }

    #[tokio::test]
    async fn interrupt_cleanup_runs_once_only_for_a_started_generation_that_is_cancelled() {
        let runtime = Arc::new(GenerationRuntime::new(None, true));
        let cleanups = Arc::new(AtomicUsize::new(0));
        let cleanup = || -> Option<InterruptCleanup> {
            let cleanups = cleanups.clone();
            Some(Box::pin(async move {
                cleanups.fetch_add(1, Ordering::SeqCst);
            }))
        };

        let completed = runtime.register_request("completed").unwrap();
        runtime
            .run_request(completed, false, cleanup(), async {
                Ok::<_, ApplicationError>(())
            })
            .await
            .unwrap();
        assert_eq!(cleanups.load(Ordering::SeqCst), 0);

        let started = AtomicBool::new(false);
        let waiting = runtime.register_request("cancelled-before-run").unwrap();
        assert!(runtime.cancel_request("cancelled-before-run"));
        let result = runtime
            .run_request(waiting, false, cleanup(), async {
                started.store(true, Ordering::SeqCst);
                Ok::<_, ApplicationError>(())
            })
            .await;
        assert!(matches!(result, Err(ApplicationError::Cancelled(_))));
        assert!(!started.load(Ordering::SeqCst));
        assert_eq!(cleanups.load(Ordering::SeqCst), 0);

        let (entered_tx, entered_rx) = tokio::sync::oneshot::channel();
        let running = runtime.register_request("cancelled").unwrap();
        let generation = runtime.run_request(running, false, cleanup(), async move {
            let _ = entered_tx.send(());
            std::future::pending::<Result<(), ApplicationError>>().await
        });
        let cancel = async {
            entered_rx.await.unwrap();
            assert!(runtime.cancel_request("cancelled"));
        };
        let (result, ()) = tokio::join!(generation, cancel);

        assert!(matches!(result, Err(ApplicationError::Cancelled(_))));
        assert_eq!(cleanups.load(Ordering::SeqCst), 1);

        let (provider_done_tx, provider_done_rx) = tokio::sync::oneshot::channel();
        runtime
            .start_stream(
                "stream-done".to_string(),
                false,
                cleanup(),
                |sender, mut cancel| async move {
                    let _ = sender.send("[DONE]".to_string());
                    let _ = cancel.changed().await;
                    let _ = provider_done_tx.send(());
                    Ok(())
                },
            )
            .await
            .unwrap();
        let _ = runtime.read_stream("stream-done", 0).await.unwrap();
        provider_done_rx.await.unwrap();
        assert!(runtime.close_stream("stream-done").await);
        tokio::task::yield_now().await;
        assert_eq!(cleanups.load(Ordering::SeqCst), 1);

        let (stream_started_tx, stream_started_rx) = tokio::sync::oneshot::channel();
        let (interrupt_done_tx, interrupt_done_rx) = tokio::sync::oneshot::channel();
        runtime
            .start_stream(
                "stream-cancelled".to_string(),
                false,
                Some(Box::pin({
                    let cleanups = cleanups.clone();
                    async move {
                        cleanups.fetch_add(1, Ordering::SeqCst);
                        let _ = interrupt_done_tx.send(());
                    }
                })),
                |sender, _cancel| async move {
                    let _sender = sender;
                    let _ = stream_started_tx.send(());
                    std::future::pending::<Result<(), ApplicationError>>().await
                },
            )
            .await
            .unwrap();
        stream_started_rx.await.unwrap();
        assert!(runtime.close_stream("stream-cancelled").await);
        interrupt_done_rx.await.unwrap();
        assert_eq!(cleanups.load(Ordering::SeqCst), 2);
    }

    #[test]
    fn stream_progress_tracker_extracts_reasoning_content_and_tokens() {
        let mut tracker = StreamProgressTracker::new(GenerationTaskKind::Chat);
        let t0 = Instant::now();

        let reasoning = r#"{"choices":[{"delta":{"reasoning_content":"先思考一下问题"}}]}"#;
        let first = tracker
            .observe_chunk(reasoning, t0)
            .expect("first reasoning chunk should emit progress");
        assert_eq!(first.kind, Some(GenerationTaskKind::Chat));
        assert_eq!(first.phase.as_deref(), Some("thinking"));
        assert_eq!(first.output_tokens, Some(7));

        let content = r#"{"choices":[{"delta":{"content":"Hello world!"}}]}"#;
        let second = tracker
            .observe_chunk(content, t0 + Duration::from_millis(100))
            .expect("phase transition from thinking to generating should emit immediately");
        assert_eq!(second.phase.as_deref(), Some("generating"));
        assert_eq!(second.output_tokens, Some(10));

        let anthropic =
            r#"{"type":"content_block_delta","delta":{"type":"text_delta","text":"你好世界"}}"#;
        assert!(
            tracker
                .observe_chunk(anthropic, t0 + Duration::from_millis(200))
                .is_none(),
            "same phase within throttle window should be throttled"
        );

        let gemini = r#"{"candidates":[{"content":{"parts":[{"text":"测试"}]}}]}"#;
        let later = tracker
            .observe_chunk(
                gemini,
                t0 + STREAM_PROGRESS_THROTTLE + Duration::from_millis(250),
            )
            .expect("chunk after throttle window should emit updated tokens");
        assert_eq!(later.phase.as_deref(), Some("generating"));
        assert_eq!(later.output_tokens, Some(16));
    }
}
