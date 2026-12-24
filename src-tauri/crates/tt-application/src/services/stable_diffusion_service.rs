use std::sync::Arc;

use serde_json::Value;
use url::Url;

use crate::dto::stable_diffusion_dto::{SdRouteResponseDto, SdRouteResponseKindDto};
use crate::errors::ApplicationError;
use crate::services::generation_runtime::GenerationRuntime;
use crate::services::request_cancellation::CancellationRegistry;
use tt_domain::models::secret::SecretKeys;
use tt_ports::generation_background::{
    GenerationBackgroundOutcome, GenerationTaskKind, GenerationTaskMeta,
};
use tt_ports::repositories::secret_repository::SecretRepository;
use tt_ports::repositories::stable_diffusion_repository::{
    SdRouteCredentials, SdRouteRequest, SdRouteResponseKind, StableDiffusionRepository,
};

const COMFY_WORKFLOW_ROUTES: [&str; 5] = [
    "comfy/workflows",
    "comfy/workflow",
    "comfy/save-workflow",
    "comfy/delete-workflow",
    "comfy/rename-workflow",
];

pub struct StableDiffusionService {
    repository: Arc<dyn StableDiffusionRepository>,
    secret_repository: Arc<dyn SecretRepository>,
    generation_runtime: Option<Arc<GenerationRuntime>>,
    active_requests: CancellationRegistry,
}

impl StableDiffusionService {
    pub fn new(
        repository: Arc<dyn StableDiffusionRepository>,
        secret_repository: Arc<dyn SecretRepository>,
    ) -> Self {
        Self {
            repository,
            secret_repository,
            generation_runtime: None,
            active_requests: CancellationRegistry::default(),
        }
    }

    pub fn with_generation_runtime(mut self, generation_runtime: Arc<GenerationRuntime>) -> Self {
        self.generation_runtime = Some(generation_runtime);
        self
    }

    pub fn resolve_user_endpoint(
        &self,
        path: &str,
        body: &Value,
    ) -> Result<Option<Url>, ApplicationError> {
        let path = normalize_path(path);
        if is_workers_ai_route(&path) || COMFY_WORKFLOW_ROUTES.contains(&path.as_str()) {
            return Ok(None);
        }
        let Some(url) = body
            .get("url")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|url| !url.is_empty())
        else {
            return Ok(None);
        };
        Url::parse(url).map(Some).map_err(|error| {
            ApplicationError::ValidationError(format!("Invalid server URL {url:?}: {error}"))
        })
    }

    pub async fn handle_request(
        &self,
        request_id: &str,
        path: String,
        body: Value,
    ) -> Result<SdRouteResponseDto, ApplicationError> {
        let path = normalize_path(&path);
        let credentials = if is_workers_ai_route(&path) {
            let Some(api_key) = self
                .secret_repository
                .read_secret(SecretKeys::WORKERS_AI, None)
                .await?
                .map(|value| value.trim().to_string())
                .filter(|value| !value.is_empty())
            else {
                return Ok(text_response(
                    400,
                    "Cloudflare Workers AI API key is required",
                ));
            };
            SdRouteCredentials::WorkersAi { api_key }
        } else {
            SdRouteCredentials::None
        };

        let request = self.active_requests.register(request_id)?;
        let background = if is_sd_generation_route(&path) {
            let meta = GenerationTaskMeta {
                kind: GenerationTaskKind::Image,
                title: None,
                model: extract_sd_model(&body),
                phase: Some("rendering".to_string()),
            };
            self.generation_runtime
                .as_ref()
                .map(|runtime| runtime.acquire_background_lease(request_id, false, &meta))
        } else {
            None
        };

        let result = self
            .repository
            .handle(
                SdRouteRequest {
                    path,
                    body,
                    credentials,
                },
                request.receiver(),
            )
            .await;
        drop(request);

        let mapped = result.map_err(ApplicationError::from);
        if let (Some(background), Some(runtime)) = (background, &self.generation_runtime) {
            let outcome = match &mapped {
                Ok(response) if response.status >= 400 => GenerationBackgroundOutcome::Failed {
                    status_code: Some(response.status),
                },
                Ok(_) => GenerationBackgroundOutcome::Succeeded,
                Err(ApplicationError::Cancelled(_)) => GenerationBackgroundOutcome::Cancelled,
                Err(ApplicationError::RateLimited(_)) => GenerationBackgroundOutcome::Failed {
                    status_code: Some(429),
                },
                Err(_) => GenerationBackgroundOutcome::Failed { status_code: None },
            };
            background.complete(outcome, runtime.notifies_completion(false));
        }

        let response = mapped?;

        Ok(SdRouteResponseDto {
            status: response.status,
            kind: match response.kind {
                SdRouteResponseKind::Json => SdRouteResponseKindDto::Json,
                SdRouteResponseKind::Text => SdRouteResponseKindDto::Text,
                SdRouteResponseKind::Empty => SdRouteResponseKindDto::Empty,
            },
            body: response.body,
        })
    }

    pub fn cancel_request(&self, request_id: &str) -> bool {
        self.active_requests.cancel(request_id)
    }
}

fn normalize_path(path: &str) -> String {
    path.trim().trim_matches('/').to_ascii_lowercase()
}

fn is_workers_ai_route(path: &str) -> bool {
    matches!(path, "workersai/models" | "workersai/generate")
}

fn is_sd_generation_route(path: &str) -> bool {
    matches!(
        path,
        "generate"
            | "comfy/generate"
            | "sdcpp/generate"
            | "workersai/generate"
            | "drawthings/generate"
    )
}

fn extract_sd_model(body: &Value) -> Option<String> {
    body.get("model")
        .and_then(Value::as_str)
        .or_else(|| {
            body.get("override_settings")
                .and_then(|settings| settings.get("sd_model_checkpoint"))
                .and_then(Value::as_str)
        })
        .map(str::trim)
        .filter(|value| !value.is_empty())
        .map(str::to_string)
}

fn text_response(status: u16, message: impl Into<String>) -> SdRouteResponseDto {
    SdRouteResponseDto {
        status,
        kind: SdRouteResponseKindDto::Text,
        body: Value::String(message.into()),
    }
}
