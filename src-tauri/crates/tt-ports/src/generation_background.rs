use tt_domain::errors::DomainError;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum GenerationBackgroundOutcome {
    Succeeded,
    Failed { status_code: Option<u16> },
    Cancelled,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum GenerationNotice {
    Standard,
    Quiet,
    Off,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum GenerationTaskKind {
    #[default]
    Chat,
    Text,
    Horde,
    Agent,
    Image,
}

impl GenerationTaskKind {
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Chat => "chat",
            Self::Text => "text",
            Self::Horde => "horde",
            Self::Agent => "agent",
            Self::Image => "image",
        }
    }
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct GenerationTaskMeta {
    pub kind: GenerationTaskKind,
    pub title: Option<String>,
    pub model: Option<String>,
    pub phase: Option<String>,
}

#[derive(Debug, Clone, Default, PartialEq, Eq)]
pub struct GenerationProgressUpdate {
    pub completed_units: u64,
    pub kind: Option<GenerationTaskKind>,
    pub phase: Option<String>,
    pub output_tokens: Option<u64>,
    pub step: Option<u32>,
    pub total_steps: Option<u32>,
    pub detail: Option<String>,
    pub title: Option<String>,
}

pub trait GenerationBackgroundRuntime: Send + Sync {
    fn shows_progress_ui(&self) -> bool {
        false
    }

    fn start(&self, task_id: &str, notice: GenerationNotice) -> Result<bool, DomainError>;

    fn start_with_meta(
        &self,
        task_id: &str,
        notice: GenerationNotice,
        _meta: &GenerationTaskMeta,
    ) -> Result<bool, DomainError> {
        self.start(task_id, notice)
    }

    fn report_progress(&self, _task_id: &str, _completed_units: u64) -> Result<(), DomainError> {
        Ok(())
    }

    fn report_progress_update(
        &self,
        task_id: &str,
        update: &GenerationProgressUpdate,
    ) -> Result<(), DomainError> {
        self.report_progress(task_id, update.completed_units)
    }

    fn finish(
        &self,
        task_id: &str,
        outcome: GenerationBackgroundOutcome,
        notify_completion: bool,
    ) -> Result<(), DomainError>;
}
