# Chat sessions plan

Goal: keep **several chats** per project, switch between them, and **delete** the ones you no longer need. Target: 1.1.0.

Status: done, released as 1.1.0. Storage: on disk, separately for each project (option A).

## 1. Today

| What | Now | Code |
|---|---|---|
| Conversation | One per project, in memory | `ChatService.history` |
| New Chat (+) | **Erases** the conversation | `ChatService.clear` |
| Running answer | One job per project, tied to the only conversation | `ChatService.job`, `activeRun` |
| Message views | One list, rebuilt with `cleared()` | `ChatPanel.messages` |
| IDE restart | Everything is lost | README, "Limits" |

## 2. What the user gets

| Action | Where | Behaviour |
|---|---|---|
| New Chat | **+** in the title bar | Opens an empty chat and **keeps** the old one. If the current chat is empty, stays on it. Attached files carry over, as today |
| Switch chat | **Chats** (clock icon) in the title bar | Popup, newest first: title, time, spinner if still answering. Type to search, Enter to open |
| Delete one chat | Trash icon on each popup row, or the Delete key; also **Delete Chat** in ⋮ | Asks for confirmation, then removes it for good. A running answer is stopped first |
| Delete all | **Delete All Chats…** in ⋮ | Asks for confirmation with the number of chats |
| Rename | **Rename Chat…** in ⋮ | Replaces the automatic title |

- **Title:** first line of the first question, cut to 50 characters. The model is never asked for a title: no hidden traffic.
- **After deleting the open chat:** the most recent other chat opens, or a new empty one.
- **Each chat has its own** messages, attached files, selected model and unsent text.
- **Answers continue in the background** when you switch chat. Each chat can have its own running answer; a local server may queue them.
- **Add to AI Chat / Ask AI About Selection** use the open chat.
- **Explain Commit** opens a new chat. The "Stop and Explain" question is no longer needed.

## 3. Design

```mermaid
flowchart LR
    P[ChatPanel] -->|open, new, delete| S[ChatService]
    A[Actions: add, ask, explain] --> S
    S --> L[ChatSession 1..n]
    S <-->|load, save, delete| D[(ChatStore)]
    L -->|events with session id| V[ConversationView 1 per open chat]
    P --> V
```

| Class | Role |
|---|---|
| `ChatSession` (new) | Id, title, times, messages, files, model, draft, plus the run state now in `ChatService` (`job`, `activeRun`, `last*` for Retry) |
| `ChatService` | Holds the sessions and the active one. `newChat`, `open`, `delete`, `deleteAll`, `rename`. A run belongs to the session that started it |
| `ConversationView` (new) | Message list, scroll position and refresh timer, moved out of `ChatPanel`. Created on first open, so a streaming answer is never rebuilt on switch |
| `ChatPanel` | Shows the active view; input, files and model box follow the active chat |
| `ChatListPopup` (new) | The searchable list with delete |
| `ChatStore` (new) | Reads and writes the files, off the EDT |

## 4. Steps

Each step builds, passes the tests and can be committed alone.

| # | Step | Checks |
|---|---|---|
| 1 | `ChatSession`; move history and run state into it. Still one chat, same behaviour | Existing tests; Stop, Retry, Continue still work |
| 2 | Several sessions in `ChatService`: new, open, delete, rename, automatic title | Unit tests: next chat after delete, delete while running, late events ignored, title |
| 3 | `ConversationView`, and switching in `ChatPanel` | IDE: switch while an answer streams, then back |
| 4 | Chats popup, delete with confirmation, ⋮ entries | IDE: mouse and keyboard, light and dark theme |
| 5 | `ChatStore` | Unit tests: round trip, broken file skipped, delete removes the file, long chats |
| 6 | Explain Commit in a new chat; README (privacy, limits), CHANGELOG, version 1.1.0 | `make test build verify` clean |

Fix on the way (step 1): `history.indexOf(userMsg)` compares by value, so asking the same text twice can update the **older** message. Compare by identity.

Also found and fixed: **Stop** waited for the next line from the server (`streamSse`), so a silent server could not be stopped and deleting a chat left it generating.

## 5. Storage (decided: A, per project)

| | A. Save on disk (chosen) | B. Memory only |
|---|---|---|
| After an IDE restart | Chats are still there | All lost, as today |
| Privacy | Questions and answers stay on this computer as plain text; Explain Commit chats include the diff | Nothing written |
| Work | Steps 1–6 | Without step 5 |

With A:

- One JSON file per chat, snake_case keys, in the IDE **config folder**: `local-ai-toolset/chats/<project>/<id>.json`. Never in the repository, so it cannot be committed by mistake.
- Attached files are saved as path and line range, **not** content. Reasoning text is not saved.
- Saved when a question is sent, when an answer ends, on rename, and when the files or the model change. Written to a temporary file, then moved, so a crash cannot leave half a file.
- Deleting a chat deletes its file. No automatic clean-up: only the user deletes.
- A major IDE upgrade copies the config folder, so the **old** version's folder can keep a copy of a chat deleted later. The README must say so.

## 6. Not included

Export, sync between computers, folders or tags, search inside messages, editing an old question.
