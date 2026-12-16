package orca.backend.opencode

import orca.agents.Model
import orca.json.JsonCodec

/** Wire DTOs for the OpenCode 2.x HTTP server (ADR 0014).
  *
  * Every shape declares only the fields orca reads or writes; jsoniter's
  * default config skips the rest, so server-side protocol additions don't break
  * decoding. Write shapes are exact (no defaults).
  */
private[opencode] object OpencodeApi:

  // --- Request bodies (written) ---

  /** A model reference; `variant` carries the effort level, and an absent one
    * selects the model's default variant.
    */
  case class ModelRef(providerID: String, id: String, variant: Option[String])
      derives JsonCodec

  /** What a [[PermissionRule]] does to a matching tool call. */
  enum PermissionEffect:
    case Allow, Deny

  object PermissionEffect:
    given JsonCodec[PermissionEffect] =
      JsonCodec.derived(using JsonCodec.lowercaseEnum)

  /** One permission rule. The server appends a session's rules after its
    * agent's, and the last rule matching a tool call wins.
    */
  case class PermissionRule(
      action: String,
      resource: String,
      effect: PermissionEffect
  ) derives JsonCodec

  /** Body of `POST /api/session`: an empty object opens a session with the
    * server's default agent and model.
    */
  case class SessionCreateBody() derives JsonCodec

  /** Body of `PATCH /api/session/{id}`: replaces the session's own rules; an
    * empty list leaves only the agent's.
    */
  case class SessionPermissionsBody(permissions: List[PermissionRule])

  object SessionPermissionsBody:
    // An omitted `permissions` keeps the session's rules, so `[]` is written.
    given JsonCodec[SessionPermissionsBody] =
      JsonCodec.derived(using JsonCodec.config.withTransientEmpty(false))

  /** Body of `POST /api/session/{id}/model`. */
  case class SwitchModelBody(model: ModelRef) derives JsonCodec

  /** Body of `POST /api/session/{id}/prompt`. */
  case class PromptBody(text: String) derives JsonCodec

  /** Body of `POST /api/session/{id}/form/{formID}/reply`: field key → value.
    */
  case class FormReplyBody(answer: Map[String, String]) derives JsonCodec

  /** The decision a permission reply sends. */
  enum PermissionDecision:
    case Once, Reject

  object PermissionDecision:
    given JsonCodec[PermissionDecision] =
      JsonCodec.derived(using JsonCodec.lowercaseEnum)

  /** Body of `POST /api/session/{id}/permission/{requestID}/reply`. */
  case class PermissionReplyBody(decision: PermissionDecision) derives JsonCodec

  // --- Response bodies (read) ---

  case class SessionInfo(id: String) derives JsonCodec

  /** `POST /api/session` response. */
  case class SessionCreated(data: SessionInfo) derives JsonCodec

  /** A model as the server reports it (a model list entry, a step's model). */
  case class ModelRead(id: String, providerID: String) derives JsonCodec:
    def toModel: Model = OpencodeModel(providerID, id)

  /** `GET /api/model/default` response; `data` is null when the server has no
    * default model.
    */
  case class DefaultModel(data: Option[ModelRead] = None) derives JsonCodec
