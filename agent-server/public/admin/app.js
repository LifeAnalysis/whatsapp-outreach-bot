const state = {
  selectedConversationId: null,
  conversations: [],
  cannedResponses: [],
  detail: null,
  inFlight: new Set(),
};

const $ = (id) => document.getElementById(id);

async function api(path, options = {}) {
  const response = await fetch(path, {
    headers: { "content-type": "application/json" },
    ...options,
  });
  const json = await response.json().catch(() => ({}));
  if (!response.ok) throw new Error(json.error || json.message || response.statusText);
  return json;
}

async function runAction(key, fn) {
  if (state.inFlight.has(key)) return;
  state.inFlight.add(key);
  setBusy(true);
  try {
    await fn();
  } catch (error) {
    showError(error);
  } finally {
    state.inFlight.delete(key);
    setBusy(false);
  }
}

async function refreshAll() {
  await Promise.all([
    refreshHealth(),
    refreshStats(),
    refreshAgents(),
    refreshCannedResponses(),
    refreshConversations(),
    refreshOutbound(),
    refreshEvents(),
  ]);
  if (state.selectedConversationId) {
    await loadConversation(state.selectedConversationId, { keepList: true });
  }
}

async function refreshHealth() {
  const health = await api("/api/outreach/health");
  $("health").textContent =
    `Supabase ${health.supabase_configured ? "connected" : "missing"} · ` +
    `OpenRouter ${health.openrouter_configured ? health.reply_model : "fallback"} · ` +
    "human approval required before Android sends";
}

async function refreshStats() {
  const stats = await api("/api/dashboard/stats");
  const campaign = stats.campaign || {};
  const replies = stats.replies || {};
  const cards = [
    ["Campaign pending", campaign.pending],
    ["Campaign sent", campaign.sent],
    ["Inbound", replies.inbound],
    ["Approvals", replies.drafts_pending_approval],
    ["Reply queue", replies.outbound_pending],
    ["Replies sent", replies.outbound_sent],
  ];
  $("stats").innerHTML = cards
    .map(([label, value]) => `<div class="stat"><strong>${value ?? 0}</strong><span>${label}</span></div>`)
    .join("");
}

async function refreshAgents() {
  const payload = await api("/api/agents");
  $("agents").innerHTML = `
    <div class="item soft">
      <div class="row">
        <strong>Execution Contract</strong>
        ${badge("human gate", "warn")}
      </div>
      <p>${escapeHtml(payload.execution_contract || "Android phones are the only sender.")}</p>
    </div>
  ` + payload.agents
    .map(
      (agent) => `
        <div class="item soft">
          <div class="row">
            <strong>${escapeHtml(agent.name)}</strong>
            ${badge(agent.usesOpenRouter ? "drafts" : "deterministic", agent.usesOpenRouter ? "good" : "")}
          </div>
          <p>${escapeHtml(agent.purpose)}</p>
          <p>Owns: ${escapeHtml(agent.owns)}</p>
        </div>
      `,
    )
    .join("");
}

async function refreshConversations() {
  state.conversations = await api("/api/conversations");
  renderConversations();
}

function renderConversations() {
  const status = $("status-filter").value;
  const rows = status
    ? state.conversations.filter((conversation) => conversation.status === status)
    : state.conversations;

  $("conversations").innerHTML = rows.length
    ? rows
        .map(
          (conversation) => `
            <button class="item ${conversation.id === state.selectedConversationId ? "active" : ""}"
              type="button"
              data-conversation-id="${conversation.id}">
              <span class="row">
                <strong>${escapeHtml(conversation.phone)}</strong>
                ${badge(conversation.status, toneForStatus(conversation.status))}
              </span>
              <span class="muted">${escapeHtml(formatDate(conversation.updated_at || conversation.created_at))}</span>
            </button>
          `,
        )
        .join("")
    : `<div class="empty">No conversations match this filter.</div>`;

  document.querySelectorAll("[data-conversation-id]").forEach((button) => {
    button.addEventListener("click", () => {
      runAction(`load-${button.dataset.conversationId}`, () => loadConversation(button.dataset.conversationId));
    });
  });
}

async function loadConversation(id, options = {}) {
  state.selectedConversationId = id;
  state.detail = await api(`/api/conversations/${id}`);
  renderConversationDetail();
  hydrateOperatorForms();
  $("redraft").disabled = false;
  enableConversationForms(true);
  if (!options.keepList) renderConversations();
}

function renderConversationDetail() {
  const detail = state.detail;
  if (!detail) {
    $("conversation-detail").innerHTML = "Select a conversation.";
    return;
  }

  const profile = detail.profile || {};
  const tags = Array.isArray(profile.tags) ? profile.tags : [];
  const timeline = [
    ...(detail.inbound_messages || []).map((message) => ({
      kind: "Inbound",
      at: message.received_at,
      body: message.body,
      tone: "",
    })),
    ...(detail.reply_drafts || []).map((draft) => ({
      kind: `Draft · ${draft.classification}`,
      at: draft.created_at,
      body: draft.body || "(no reply body)",
      tone: draft.risk_level === "high" ? "bad" : draft.risk_level === "medium" ? "warn" : "good",
      draft,
    })),
    ...(detail.outbound_messages || []).map((message) => ({
      kind: "Outbound",
      at: message.sent_at || message.created_at,
      body: message.body,
      tone: toneForStatus(message.status),
      outbound: message,
    })),
  ].sort((a, b) => String(a.at || "").localeCompare(String(b.at || "")));

  $("conversation-detail").innerHTML = `
    <div class="item soft">
      <div class="row">
        <div>
          <strong>${escapeHtml(profile.display_name || detail.conversation.phone)}</strong>
          <p>${escapeHtml(detail.conversation.phone)}</p>
        </div>
        ${badge(detail.conversation.status, toneForStatus(detail.conversation.status))}
      </div>
      <div class="profile-strip">
        ${tags.length ? tags.map((tag) => badge(tag, "info")).join("") : `<span class="muted">No tags yet.</span>`}
      </div>
    </div>

    <div class="timeline">
      <h3>Timeline</h3>
      ${timeline.length ? timeline.map(renderTimelineItem).join("") : `<div class="empty">No messages yet.</div>`}

      <h3>Notes</h3>
      ${(detail.notes || []).length ? detail.notes.map(renderNote).join("") : `<div class="empty">No notes yet.</div>`}
    </div>
  `;

  document.querySelectorAll("[data-approve-draft]").forEach((button) => {
    button.addEventListener("click", () => {
      const draftId = button.dataset.approveDraft;
      const textarea = document.querySelector(`[data-draft-body="${draftId}"]`);
      runAction(`approve-${draftId}`, () => approveDraft(draftId, textarea?.value));
    });
  });
  document.querySelectorAll("[data-reject-draft]").forEach((button) => {
    button.addEventListener("click", () => runAction(`reject-${button.dataset.rejectDraft}`, () => rejectDraft(button.dataset.rejectDraft)));
  });
}

function renderTimelineItem(item) {
  if (item.draft) return renderDraft(item.draft);
  if (item.outbound) return renderOutbound(item.outbound);
  return `
    <div class="item">
      <div class="row"><strong>${escapeHtml(item.kind)}</strong><span class="muted">${escapeHtml(formatDate(item.at))}</span></div>
      <div class="message">${escapeHtml(item.body)}</div>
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
      ${
        needsApproval
          ? `<label class="draft-editor">
              Review exact text
              <textarea data-draft-body="${draft.id}" rows="4">${escapeHtml(draft.body || "")}</textarea>
            </label>`
          : `<div class="message">${escapeHtml(draft.body || "(no reply body)")}</div>`
      }
      <p>${escapeHtml(draft.risk_reason || "Human approval required before queueing.")}</p>
      <div class="row">
        ${badge(draft.status, draft.status === "queued" ? "warn" : "")}
        ${
          needsApproval
            ? `<span class="actions">
                <button data-approve-draft="${draft.id}" type="button">Approve to phone queue</button>
                <button class="danger" data-reject-draft="${draft.id}" type="button">Reject</button>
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
        ${badge(message.status, toneForStatus(message.status))}
      </div>
      <div class="message">${escapeHtml(message.body)}</div>
      <p>${escapeHtml(message.error_message || formatDate(message.sent_at || message.created_at))}</p>
    </div>
  `;
}

function renderNote(note) {
  return `
    <div class="item soft">
      <div class="row"><strong>${escapeHtml(note.created_by || "operator")}</strong><span class="muted">${escapeHtml(formatDate(note.created_at))}</span></div>
      <div class="message">${escapeHtml(note.body)}</div>
    </div>
  `;
}

async function refreshOutbound() {
  const rows = await api("/api/messages/outbound");
  $("outbound").innerHTML = rows.length
    ? rows.map(renderOutbound).join("")
    : `<div class="empty">No approved replies waiting for Android.</div>`;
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
                <span class="muted">${escapeHtml(formatDate(event.created_at))}</span>
              </div>
              <pre>${escapeHtml(JSON.stringify(event.output || event.input || {}, null, 2))}</pre>
            </div>
          `,
        )
        .join("")
    : `<div class="empty">No agent events yet.</div>`;
}

async function refreshCannedResponses() {
  state.cannedResponses = await api("/api/canned-responses").catch(() => []);
  renderCannedResponses();
}

function renderCannedResponses() {
  $("canned-responses").innerHTML = state.cannedResponses.length
    ? state.cannedResponses
        .filter((row) => row.is_active !== false)
        .map(
          (row) => `
            <button class="item" type="button" data-use-canned="${row.id}">
              <span class="row">
                <strong>${escapeHtml(row.name)}</strong>
                ${row.shortcut ? badge(`/${row.shortcut}`) : ""}
              </span>
              <span class="message">${escapeHtml(row.body)}</span>
              <span class="muted">${escapeHtml(row.category || "General")} · used ${row.usage_count || 0}</span>
            </button>
          `,
        )
        .join("")
    : `<div class="empty">No canned replies yet. Add the first one.</div>`;

  document.querySelectorAll("[data-use-canned]").forEach((button) => {
    button.addEventListener("click", () => useCannedResponse(button.dataset.useCanned));
  });
}

function useCannedResponse(id) {
  const response = state.cannedResponses.find((row) => row.id === id);
  if (!response) return;
  const detail = state.detail;
  const profile = detail?.profile || {};
  const phone = detail?.conversation?.phone || "";
  const rendered = renderTemplate(response.body, {
    contact_name: profile.display_name || phone || "there",
    phone_number: phone,
  });
  $("manual-draft-form").elements.body.value = rendered;
  api(`/api/canned-responses/${id}/use`, { method: "POST", body: "{}" }).catch(() => {});
}

function hydrateOperatorForms() {
  const detail = state.detail;
  const profile = detail?.profile || {};
  $("profile-form").elements.display_name.value = profile.display_name || "";
  $("profile-form").elements.tags.value = Array.isArray(profile.tags) ? profile.tags.join(", ") : "";
  $("note-form").reset();
  $("manual-draft-form").reset();
}

function enableConversationForms(enabled) {
  ["profile-form", "note-form", "manual-draft-form"].forEach((id) => {
    Array.from($(id).elements).forEach((element) => {
      if (element.tagName === "BUTTON") element.disabled = !enabled;
    });
  });
}

async function approveDraft(id, body) {
  await api(`/api/drafts/${id}/approve`, {
    method: "POST",
    body: JSON.stringify({ body }),
  });
  await refreshAll();
}

async function rejectDraft(id) {
  await api(`/api/drafts/${id}/reject`, { method: "POST", body: "{}" });
  await refreshAll();
}

function badge(value, tone = "") {
  return `<span class="badge ${tone}">${escapeHtml(value || "unknown")}</span>`;
}

function toneForStatus(status) {
  if (["sent", "open", "closed"].includes(status)) return "good";
  if (["failed", "rejected", "suppressed", "angry", "unsubscribe"].includes(status)) return "bad";
  if (["pending", "processing", "queued", "waiting_approval", "needs_reply"].includes(status)) return "warn";
  return "";
}

function formatDate(value) {
  if (!value) return "";
  const date = new Date(value);
  if (Number.isNaN(date.getTime())) return String(value);
  return date.toLocaleString();
}

function renderTemplate(template, context) {
  return String(template).replace(/\{\{\s*([a-zA-Z0-9_]+)\s*\}\}/g, (_match, key) => {
    return context[key] == null ? "" : String(context[key]);
  });
}

function escapeHtml(value) {
  return String(value ?? "")
    .replaceAll("&", "&amp;")
    .replaceAll("<", "&lt;")
    .replaceAll(">", "&gt;")
    .replaceAll('"', "&quot;")
    .replaceAll("'", "&#039;");
}

function showError(error) {
  $("health").innerHTML = `<span class="error">${escapeHtml(error instanceof Error ? error.message : String(error))}</span>`;
}

function setBusy(isBusy) {
  document.body.setAttribute("aria-busy", isBusy ? "true" : "false");
  $("refresh").disabled = isBusy;
}

$("refresh").addEventListener("click", () => runAction("refresh", refreshAll));
$("status-filter").addEventListener("change", renderConversations);
$("redraft").addEventListener("click", () => {
  if (!state.selectedConversationId) return;
  runAction("redraft", async () => {
    await api(`/api/conversations/${state.selectedConversationId}/draft`, { method: "POST", body: "{}" });
    await refreshAll();
  });
});

$("inbound-form").addEventListener("submit", (event) => {
  event.preventDefault();
  const form = new FormData(event.currentTarget);
  runAction("inbound", async () => {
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
  });
});

$("profile-form").addEventListener("submit", (event) => {
  event.preventDefault();
  if (!state.selectedConversationId) return;
  const form = new FormData(event.currentTarget);
  runAction("profile", async () => {
    await api(`/api/conversations/${state.selectedConversationId}/profile`, {
      method: "PATCH",
      body: JSON.stringify({
        display_name: form.get("display_name"),
        tags: String(form.get("tags") || "")
          .split(",")
          .map((tag) => tag.trim())
          .filter(Boolean),
      }),
    });
    await refreshAll();
  });
});

$("note-form").addEventListener("submit", (event) => {
  event.preventDefault();
  if (!state.selectedConversationId) return;
  const form = new FormData(event.currentTarget);
  runAction("note", async () => {
    await api(`/api/conversations/${state.selectedConversationId}/notes`, {
      method: "POST",
      body: JSON.stringify({ body: form.get("body") }),
    });
    await loadConversation(state.selectedConversationId, { keepList: true });
  });
});

$("manual-draft-form").addEventListener("submit", (event) => {
  event.preventDefault();
  if (!state.selectedConversationId) return;
  const form = new FormData(event.currentTarget);
  runAction("manual-draft", async () => {
    await api(`/api/conversations/${state.selectedConversationId}/manual-draft`, {
      method: "POST",
      body: JSON.stringify({
        body: form.get("body"),
        classification: form.get("classification"),
        risk_level: "low",
      }),
    });
    event.currentTarget.reset();
    await refreshAll();
  });
});

$("toggle-canned-form").addEventListener("click", () => {
  $("canned-form").classList.toggle("hidden");
});

$("canned-form").addEventListener("submit", (event) => {
  event.preventDefault();
  const form = new FormData(event.currentTarget);
  runAction("canned", async () => {
    await api("/api/canned-responses", {
      method: "POST",
      body: JSON.stringify({
        name: form.get("name"),
        shortcut: form.get("shortcut"),
        category: form.get("category"),
        body: form.get("body"),
      }),
    });
    event.currentTarget.reset();
    $("canned-form").classList.add("hidden");
    await refreshCannedResponses();
  });
});

enableConversationForms(false);
refreshAll().catch(showError);
