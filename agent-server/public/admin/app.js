const state = {
  selectedConversationId: null,
};

const $ = (id) => document.getElementById(id);

async function api(path, options = {}) {
  const response = await fetch(path, {
    headers: { "content-type": "application/json" },
    ...options,
  });
  const json = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(json.error || response.statusText);
  return json;
}

async function refreshAll() {
  await Promise.all([
    refreshHealth(),
    refreshStats(),
    refreshAgents(),
    refreshConversations(),
    refreshOutbound(),
    refreshEvents(),
  ]);
  if (state.selectedConversationId) {
    await loadConversation(state.selectedConversationId);
  }
}

async function refreshAgents() {
  const payload = await api("/api/agents");
  $("agents").innerHTML = payload.agents
    .map(
      (agent) => `
        <div class="item">
          <div class="row">
            <strong>${escapeHtml(agent.name)}</strong>
            ${badge(agent.usesOpenRouter ? "OpenRouter" : "deterministic", agent.usesOpenRouter ? "good" : "")}
          </div>
          <p>${escapeHtml(agent.purpose)}</p>
          <p>Owns: ${escapeHtml(agent.owns)}</p>
        </div>
      `,
    )
    .join("");
}

async function refreshHealth() {
  const health = await api("/api/outreach/health");
  $("health").textContent =
    `Supabase ${health.supabase_configured ? "connected" : "missing"} · ` +
    `OpenRouter ${health.openrouter_configured ? health.reply_model : "fallback"}`;
}

async function refreshStats() {
  const stats = await api("/api/dashboard/stats");
  const campaign = stats.campaign || {};
  const replies = stats.replies || {};
  const cards = [
    ["Campaign pending", campaign.pending],
    ["Campaign sent", campaign.sent],
    ["Inbound", replies.inbound],
    ["Draft approvals", replies.drafts_pending_approval],
    ["Reply queue", replies.outbound_pending],
    ["Replies sent", replies.outbound_sent],
  ];
  $("stats").innerHTML = cards
    .map(([label, value]) => `<div class="stat"><strong>${value ?? 0}</strong><span>${label}</span></div>`)
    .join("");
}

async function refreshConversations() {
  const conversations = await api("/api/conversations");
  $("conversations").innerHTML = conversations.length
    ? conversations
        .map(
          (conversation) => `
            <button class="item ${conversation.id === state.selectedConversationId ? "active" : ""}"
              data-conversation-id="${conversation.id}">
              <span class="row">
                <strong>${escapeHtml(conversation.phone)}</strong>
                ${badge(conversation.status)}
              </span>
              <span class="muted">${escapeHtml(conversation.updated_at || conversation.created_at || "")}</span>
            </button>
          `,
        )
        .join("")
    : `<div class="empty">No conversations yet.</div>`;

  document.querySelectorAll("[data-conversation-id]").forEach((button) => {
    button.addEventListener("click", () => loadConversation(button.dataset.conversationId));
  });
}

async function loadConversation(id) {
  state.selectedConversationId = id;
  const detail = await api(`/api/conversations/${id}`);
  const inbound = detail.inbound_messages || [];
  const drafts = detail.reply_drafts || [];
  const outbound = detail.outbound_messages || [];
  $("conversation-detail").innerHTML = `
    <div class="item">
      <div class="row">
        <strong>${escapeHtml(detail.conversation.phone)}</strong>
        ${badge(detail.conversation.status)}
      </div>
    </div>
    <h2>Inbound</h2>
    ${inbound.map(renderInbound).join("") || `<div class="empty">No inbound messages.</div>`}
    <h2>Drafts</h2>
    ${drafts.map(renderDraft).join("") || `<div class="empty">No drafts.</div>`}
    <h2>Outbound</h2>
    ${outbound.map(renderOutbound).join("") || `<div class="empty">Nothing queued.</div>`}
  `;

  document.querySelectorAll("[data-approve-draft]").forEach((button) => {
    button.addEventListener("click", () => approveDraft(button.dataset.approveDraft));
  });
  document.querySelectorAll("[data-reject-draft]").forEach((button) => {
    button.addEventListener("click", () => rejectDraft(button.dataset.rejectDraft));
  });
  await refreshConversations();
}

async function refreshOutbound() {
  const rows = await api("/api/messages/outbound");
  $("outbound").innerHTML = rows.length
    ? rows.map(renderOutbound).join("")
    : `<div class="empty">Outbound queue is empty.</div>`;
}

async function refreshEvents() {
  const rows = await api("/api/agents/events");
  $("events").innerHTML = rows.length
    ? rows
        .map(
          (event) => `
            <div class="item">
              <div class="row">
                <strong>${escapeHtml(event.actor)} · ${escapeHtml(event.event_type)}</strong>
                <span class="muted">${escapeHtml(event.created_at || "")}</span>
              </div>
              <pre>${escapeHtml(JSON.stringify(event.output || event.input || {}, null, 2))}</pre>
            </div>
          `,
        )
        .join("")
    : `<div class="empty">No agent events.</div>`;
}

function renderInbound(message) {
  return `
    <div class="item">
      <div class="row"><strong>Inbound</strong><span class="muted">${escapeHtml(message.received_at || "")}</span></div>
      <div class="message">${escapeHtml(message.body)}</div>
    </div>
  `;
}

function renderDraft(draft) {
  const needsApproval = draft.status === "pending_approval";
  return `
    <div class="item">
      <div class="row">
        <strong>Draft · ${escapeHtml(draft.classification)}</strong>
        ${badge(draft.risk_level, draft.risk_level === "high" ? "bad" : draft.risk_level === "medium" ? "warn" : "good")}
      </div>
      <div class="message">${escapeHtml(draft.body || "(no reply body)")}</div>
      <p>${escapeHtml(draft.risk_reason || "")}</p>
      <div class="row">
        ${badge(draft.status)}
        ${
          needsApproval
            ? `<span class="actions">
                <button data-approve-draft="${draft.id}">Approve</button>
                <button class="danger" data-reject-draft="${draft.id}">Reject</button>
              </span>`
            : ""
        }
      </div>
    </div>
  `;
}

function renderOutbound(message) {
  return `
    <div class="item">
      <div class="row">
        <strong>${escapeHtml(message.phone)}</strong>
        ${badge(message.status, message.status === "sent" ? "good" : message.status === "failed" ? "bad" : "warn")}
      </div>
      <div class="message">${escapeHtml(message.body)}</div>
      <p>${escapeHtml(message.error_message || message.created_at || "")}</p>
    </div>
  `;
}

async function approveDraft(id) {
  await api(`/api/drafts/${id}/approve`, { method: "POST", body: "{}" });
  await refreshAll();
}

async function rejectDraft(id) {
  await api(`/api/drafts/${id}/reject`, { method: "POST", body: "{}" });
  await refreshAll();
}

function badge(value, tone = "") {
  return `<span class="badge ${tone}">${escapeHtml(value || "unknown")}</span>`;
}

function escapeHtml(value) {
  return String(value)
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;")
    .replaceAll("'", "&#039;");
}

$("refresh").addEventListener("click", () => refreshAll().catch(showError));
$("inbound-form").addEventListener("submit", async (event) => {
  event.preventDefault();
  const form = new FormData(event.currentTarget);
  try {
    const result = await api("/api/inbound", {
      method: "POST",
      body: JSON.stringify({
        phone: form.get("phone"),
        body: form.get("body"),
        source: "admin",
      }),
    });
    event.currentTarget.reset();
    state.selectedConversationId = result.conversation.id;
    await refreshAll();
  } catch (error) {
    showError(error);
  }
});

function showError(error) {
  $("health").textContent = error instanceof Error ? error.message : String(error);
}

refreshAll().catch(showError);
