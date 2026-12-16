package orca.backend.opencode

import orca.json.JsonCodec

/** Wire DTOs for the OpenCode 2.x HTTP server (ADR 0014).
  *
  * Every shape declares only the fields orca reads or writes; jsoniter's
  * default config skips the rest, so server-side protocol additions don't break
  * decoding. Write shapes are exact (no defaults).
  */
private[opencode] object OpencodeApi:

  // --- Request bodies (written) ---

  /** A model reference; `variant` carries the effort level. */
  case class ModelRef(providerID: String, id: String, variant: Option[String])
      derives JsonCodec

  /** One permission rule. The server appends a session's rules after its
    * agent's, and the last rule matching a tool call wins.
    */
  case class PermissionRule(action: String, resource: String, effect: String)
      derives JsonCodec

  /** The values a [[PermissionRule]]'s `effect` takes. */
  object PermissionEffect:
    val Allow: String = "allow"
    val Deny: String = "deny"

  /** Body of `POST /api/session`: an empty object opens a session with the
    * server's default agent and model.
    */
  case class SessionCreateBody() derives JsonCodec

  /** Body of `PATCH /api/session/{id}`: replaces the session's own rules; an
    * empty list leaves only the agent's.
    */
  case class SessionPermissionsBody(permissions: List[PermissionRule])
      derives JsonCodec

  /** Body of `POST /api/session/{id}/model`. */
  case class SwitchModelBody(model: ModelRef) derives JsonCodec

  /** Body of `POST /api/session/{id}/prompt`. */
  case class PromptBody(text: String) derives JsonCodec

  /** Body of `POST /api/session/{id}/form/{formID}/reply`: field key → value.
    */
  case class FormReplyBody(answer: Map[String, String]) derives JsonCodec

  /** Body of `POST /api/session/{id}/permission/{requestID}/reply`; `decision`
    * is one of [[PermissionDecision]].
    */
  case class PermissionReplyBody(decision: String) derives JsonCodec

  /** The decisions a permission reply accepts. */
  object PermissionDecision:
    val Once: String = "once"
    val Reject: String = "reject"

  // --- Response bodies (read) ---

  case class SessionInfo(id: String) derives JsonCodec

  /** `POST /api/session` response. */
  case class SessionCreated(data: SessionInfo) derives JsonCodec

  /** `GET /api/model/default` response; `data` is null when the server has no
    * default model.
    */
  case class DefaultModel(data: Option[ModelRefRead] = None) derives JsonCodec

  case class ModelRefRead(id: String, providerID: String) derives JsonCodec
