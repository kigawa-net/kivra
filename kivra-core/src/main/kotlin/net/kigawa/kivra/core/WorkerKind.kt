package net.kigawa.kivra.core

/*
 * The execution subject (ADR 0033): who performs work. HUMAN is an operator; AI is the AI principal; AGENT is a coding
 * agent through the agent API (stage 3); SYSTEM is a safety guard or a timer; LLM is the LLM stop approver (ADR 0021 L5).
 * A worker's kind says what it is; its role (assignee role, project membership) says what it may do. The two are kept apart.
 */
enum class WorkerKind { HUMAN, AI, AGENT, SYSTEM, LLM }
