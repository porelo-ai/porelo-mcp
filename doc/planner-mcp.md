# Planner MCP

`porelo-mcp planner` lets your AI coding agent read and update your project's planning board over MCP while the planner
runs for your account on that machine, started by the Porelo window or as your user service.

- **Stories and issues**: list, search, and read stories, issues, and their structured text parts without editing Git
  files by hand.
- **Safe edits**: write issue texts, fields, blockers, and state moves with version checks so concurrent changes are
  not overwritten.
- **Workflow rules**: inspect workflow states, list story rule breaches, and preview or save warning corrections.
- **On the machine it runs on**: `porelo-mcp planner` talks to the planner of your account on the machine it runs on,
  over the planner's own socket, which only your account can open, and what it writes there has you as its maker. It
  is never offered inside a Porelo task: an agent in a task reaches the planner of the machine the task runs on
  through its own task socket, when its signed project file lists `planner` under `signed` and its key is certified.

## How to add it

1. Install the `porelo-mcp` package (see [How it is installed](index.md#how-it-is-installed)).
2. Make sure the planner runs for your account: open the Porelo window, or run it as your user service.
3. Add it to your agent. In Claude Code:

   ```sh
   claude mcp add porelo-planner -- porelo-mcp planner
   ```

   In another MCP client, add a server with the command `porelo-mcp` and the argument `planner`.

`porelo-mcp planner` finds the planner's socket in your runtime directory before every call and checks that only your
account could have made it.

In detail: [The planner of this machine](binding.md#the-planner-of-this-machine)

## You want to see what is on the board

You ask your agent: "Show me the board outline for project `example` and find any items mentioning retry."

The agent calls `getOutline`:

```json
{
  "project": "example"
}
```

The planner returns the stories and standalone issues in short form:

```json
{
  "revision": "rev-12",
  "stories": [
    {
      "id": "ST1",
      "title": "Reliable background jobs",
      "state": "In Progress",
      "priority": "High",
      "issues": [
        {
          "id": "EX1",
          "title": "Add retry backoff to worker",
          "state": "Backlog",
          "size": null,
          "priority": "High"
        }
      ]
    }
  ],
  "issues": [],
  "next": null
}
```

The agent then calls `searchItems`:

```json
{
  "project": "example",
  "words": "retry"
}
```

The planner returns the matching items and where the word appeared:

```json
{
  "revision": "rev-12",
  "matches": [
    {
      "id": "EX1",
      "kind": "ISSUE",
      "title": "Add retry backoff to worker",
      "state": "Backlog",
      "found": ["title"]
    }
  ],
  "more": false,
  "next": null
}
```

## You want your agent to read an issue and write its analysis to the board

Every edit carries a `seen` map with the item version the agent read, so the planner refuses the save if someone
changed the issue meanwhile. You ask your agent: "Read issue `EX1` in project `example`, write an implementation plan
into it, set its size to `M`, and move it to `Analyzed`."

The agent calls `getIssue`:

```json
{
  "project": "example",
  "issue": "EX1"
}
```

The planner returns the issue, including its current `version` and text:

```json
{
  "revision": "rev-12",
  "issue": {
    "id": "EX1",
    "version": "4e07408562bedb8b60ce05c1decfe3ad16b72230",
    "repository": "app",
    "title": "Add retry backoff to worker",
    "state": "Backlog",
    "size": null,
    "priority": "High",
    "text": "Retries currently run immediately and overload the queue."
  }
}
```

The agent writes its plan with `setIssueText`, passing the version it saw in `seen`:

```json
{
  "project": "example",
  "issue": "EX1",
  "body": {
    "plan": "1. Add exponential backoff with jitter.\n2. Cap retries at 5 attempts.",
    "seen": {
      "EX1": "4e07408562bedb8b60ce05c1decfe3ad16b72230"
    }
  }
}
```

The same write sets the issue's labels in `labels`, as `setStoryText` does for a story and `createIssue` for a new
issue. The planner offers nine: the seven topic labels `documentation`, `security`, `tests`, `build`,
`dependencies`, `performance` and `usability`, and the two platform labels `windows` (WSL included) and `macos`.
Without `labels` an edit leaves the labels as they are. With it, a label named is put on and one left out is taken
off; a label the planner does not set stays as it is. Any other name is refused, as `LabelNotAllowed` on an edit
and as `IssueNotAllowed` on a new issue, and so is a name given twice, as `EditNotAllowed` or `IssueNotAllowed`.

The planner saves the edit and returns the new item version:

```json
{
  "revision": "rev-13",
  "versions": {
    "EX1": "6b86b273ff34fce19d6b804eff5a3f5747ada4ea"
  }
}
```

The agent uses that new version in `setIssueFields` to set the size and estimate:

```json
{
  "project": "example",
  "issue": "EX1",
  "body": {
    "size": "M",
    "estimateMinutes": 45,
    "seen": {
      "EX1": "6b86b273ff34fce19d6b804eff5a3f5747ada4ea"
    }
  }
}
```

The planner saves the fields and returns the updated version:

```json
{
  "revision": "rev-14",
  "versions": {
    "EX1": "d4735e3a265e16eee03f59718b9b5d03019c07d8"
  }
}
```

The agent then calls `moveIssues` to move the issue to `Analyzed`:

```json
{
  "project": "example",
  "body": {
    "moves": [
      {
        "issue": "EX1",
        "to": "Analyzed"
      }
    ]
  }
}
```

The planner judges the move by the rules at once and queues it, without waiting for the tracker. It answers each
issue's state, `QUEUED`, `UNCHANGED` when it stood there already, or `REFUSED` with the refusal, and the id of the
queued save, which is absent when nothing was queued:

```json
{
  "save": "3f2b8c1e-9a4d-4e6f-b1c2-7d8e9f0a1b2c",
  "items": [
    {
      "id": "EX1",
      "state": "QUEUED"
    }
  ]
}
```

The move is queued, not yet saved. To learn how it ended, the agent calls `getSave` with that id:

```json
{
  "project": "example",
  "save": "3f2b8c1e-9a4d-4e6f-b1c2-7d8e9f0a1b2c"
}
```

While the save waits or is being written, the planner answers `QUEUED` or `SAVING`, and the agent asks again later.
Once the save is written, it answers `SAVED` with the revision it left, and a `note` when the tracker had not told
whether the write stood and the planner settled it itself; a save that was held answers `HELD` with the reason:

```json
{
  "id": "3f2b8c1e-9a4d-4e6f-b1c2-7d8e9f0a1b2c",
  "state": "SAVED",
  "ending": "SAVED",
  "revision": "rev-15",
  "items": ["EX1"]
}
```

Beside the state, `ending` says how the save ended, or that it waits for the tracker, and with it what the agent does
next:

| `ending` | `state` | What it means | What the agent does |
|---|---|---|---|
| `SAVED` | `SAVED` | The save is written. | It goes on. |
| `NEEDLESS` | `SAVED` | Nothing was left to write. | It goes on. |
| `REFUSED` | `HELD` | The save was refused, and nothing of what was refused was written. Nobody is asked to decide on it. | It reads the reason and the board, corrects the save and sends what is missing as a new one, with a new `requestKey` where it gives one: the old key answers as the first call did and sends nothing. |
| `UNKNOWN` | `HELD` | The save may have been written. The planner reads the board again by itself to tell. | It never takes the save as not saved and does not send it again. It asks `getSave` again later. |
| `HELD` | `HELD` | The save waits for your decision in the Porelo window. | It does not send the save again. |
| `NOT_SENT` | not ended yet | The save waits until the tracker can be reached again. | It asks `getSave` again later. |

Every save in state `HELD` carries its `reason`. Without an `ending`, the state decides:

- `QUEUED` or `SAVING`: the save waits for its turn or is being written. The agent asks again later.
- `HELD`: the save stopped part way, and more of it may be written than `items` names. The agent reads the board before
  it sends anything again.

An agent treats a name it does not know as no `ending`.

## You want to add a new issue and check board rules

You ask your agent: "Create an issue in project `example` for repository `app` to log failed retries, then check if any
story rules are broken."

The agent calls `createIssue`:

```json
{
  "project": "example",
  "body": {
    "repository": "app",
    "title": "Log exhausted retry attempts",
    "mustBeTrue": "A warning line is written when all retries fail.",
    "size": "S",
    "seen": {}
  }
}
```

The planner saves the new issue and returns its id and version:

```json
{
  "id": "EX2",
  "revision": "rev-16",
  "versions": {
    "EX2": "7902699be42c8a8e46fbbb4501726517e86b22c5"
  }
}
```

The agent then calls `listBreaches`:

```json
{
  "project": "example"
}
```

The planner reports the new issue is not assigned to a story yet:

```json
{
  "revision": "rev-16",
  "breaches": [
    {
      "rule": "IssueInNoStory",
      "story": null,
      "issues": ["EX2"],
      "words": "EX2 is not in any story."
    }
  ]
}
```

## You want a save whose answer was lost to be made only once

The answer to a save can be lost, when the connection breaks or the planner takes longer than the call waits. The
save may still have been made. So that nothing stands on the board twice, the agent gives each save a key of its own in
`requestKey`, such as a random UUID, and a new one for every new save.

You ask your agent: "Create an issue in project `example` for repository `app` to count dropped jobs." The agent calls
`createIssue` with a key:

```json
{
  "project": "example",
  "body": {
    "requestKey": "0b8f6c1e-5d27-4a93-9c44-e1f7a2d3b650",
    "repository": "app",
    "title": "Count dropped jobs",
    "mustBeTrue": "A counter tells how many jobs were dropped.",
    "size": "S",
    "seen": {}
  }
}
```

No answer comes, and the tool's error `NO_ANSWER` says to send the same call again with the same `requestKey`. The
agent does so and changes nothing in it. The planner knows the key, makes no second issue and gives the first call's
answer:

```json
{
  "id": "EX3",
  "revision": "rev-17",
  "versions": {
    "EX3": "4b227777d4dd1fc61c6f884f48641d02b4d121d3"
  }
}
```

The same key with any other content, or from another caller, is the planner's refusal `RequestKeyReused` with status
409, and nothing is written. So is a key whose save the planner no longer keeps; then the agent reads the board before
it sends anything again. `confirm` is content too, so a call sent again with it takes a new key. A save that
carried no key and whose answer was lost is not sent again before the agent has read what the board holds. The four
writes to a running plan take no key and are sent again as they were, as [their group](#group-plan) says.

When the planner cannot read or write its own files for the saves, a call that needs them is refused as
`SavesUnavailable` with status 503. Its `reason` says why, and `nothingSaved` tells the agent how to go on:

| `nothingSaved` | What it means | What the agent does |
|---|---|---|
| `true` | Nothing of the call was written or will be, and a `requestKey` it carried is free. | It may send the same call again, with the same key where it carried one. |
| `false` | The save may be written, or may still be. | It asks `getSave` with the key, or reads the items where the call carried none, before it sends anything again. |

To ask what became of a save without sending it again, the agent calls `getSave` with the key in place of the save's
id:

```json
{
  "project": "example",
  "save": "0b8f6c1e-5d27-4a93-9c44-e1f7a2d3b650"
}
```

The planner keeps the newest 1,000 ended saves of a project, and in a project without an adapter only until it stops.
When much time has passed or the planner was started anew, the agent therefore asks with `getSave` before it sends the
save again.

A save the planner still keeps answers its state, as a queued move does. Otherwise the refusal says what to do:

| Refusal | Status | What the agent does |
|---|---|---|
| `NeverTaken` | 404 | The planner never took the save. The agent may send it. |
| `NoLongerKept` | 410 | The planner took it, but no longer keeps how it ended. The agent looks on the board first. |
| `SaveNotTold` | 404 | The planner cannot tell which of the two it is. The agent looks on the board first. |

## You want your agent to attach a picture or read one

You ask your agent: "Attach `shots/login.png` to issue `EX1`."

The agent calls `attachFile`, with the item's version as it read it:

```json
{
  "project": "example",
  "item": "EX1",
  "name": "login.png",
  "type": "image/png",
  "version": "v7",
  "file": "shots/login.png"
}
```

- `file` is a path in the folder your agent started `porelo-mcp` in. Nothing outside that folder is ever read, nor a
  link, nor anything whose name starts with a dot. Started in your home folder, it reads and writes no file at all.
- It takes no `requestKey`: when the answer is lost, the agent reads the item before it attaches the file again.
- The planner says which types and sizes the forge takes, and refuses any other by name.

To read an attachment the agent calls `fetchAttachment` with the attachment's `id`. A small PNG, JPEG, GIF or WebP is
shown to it as an image. Every other file is written into the subfolder `attachments` of that folder, which is made when
it is missing, and the answer names its path; the name gets a leading `_`, so no tool takes the file for one of yours. A
file that is there already is never replaced: the tool answers `FileExists`.

The answer also names the file's address as `url`. The agent compares it with the attachment's `url` in the item, both
without query and fragment. When they differ, the item was changed since the agent read it, and it reads the item again.

An agent in a task can only fetch. Its files lie under `/porelo/files`, where it can read them and not change them, and
`attachFile` is not offered to it.

In detail: [Files](binding.md#files)

## You want your agent to read the plan its work runs under

A plan is the planner's own object over a project's running work: its bounds, its stories with their baselines and
forecast ends, the placements of their issues and every change as an event. A project may run several plans at once,
each with an id of its own. A plan begins as a draft, the issues chosen for it, and starts when the draft is released.
An agent reads all of it; making, changing and releasing a draft, setting a plan's inputs and ending a plan stay
yours, in the Porelo window, and are no tools. Only a running plan's assistant changes single inputs of its own plan,
with `changePlanInputs`.

Plans need the Matrix homeserver on the machine the planner runs on. You ask your agent: "Show me the plan of project
`example`, where the work of the agent `Core` is placed, and what changed since revision 1."

The agent calls `getProjectPlans` for the project's plans:

```json
{
  "project": "example"
}
```

The planner lists the plans, drafts among them, the oldest first; a project that never had one answers an empty list:

```json
{
  "plans": [
    {
      "id": "plan-20261210-1",
      "name": "Retries",
      "state": "RUNNING",
      "started": "2026-12-10T18:28:00Z"
    }
  ]
}
```

The agent calls `getPlan` with that id for the plan's head:

```json
{
  "project": "example",
  "plan": "plan-20261210-1"
}
```

The planner answers the plan as last computed:

```json
{
  "id": "plan-20261210-1",
  "name": "Retries",
  "state": "RUNNING",
  "revision": 7,
  "bounds": { "end": "2026-12-11T06:28:00Z", "tokens": 600000000 },
  "held": [],
  "stories": [
    {
      "story": "ST1",
      "baseline": { "at": "2026-12-10T18:28:00Z", "end": "2026-12-11T00:30:00Z" },
      "endByEstimates": "2026-12-11T00:10:00Z",
      "milestones": ["JOINED", "TASK_STARTED"]
    }
  ]
}
```

With `"placements": true` the answer also places each issue as `<story>:<issue>`, a sub-issue's step as
`<story>:<issue>:<sub-issue>`, each in its lane, the agent that builds it, with its order and reason; an issue of no
story stands under its own id. A plan the project does not hold is the planner's refusal `NoPlan` with status 404.

To pick out placements, the agent asks `queryPlans` over the view `placements`; the views `plan` and `planEvents` hold
the head and the events. The three views show one plan, the project's newest running one, else its newest ended one.
Issues, stories, blockers and breaches are asked with `queryTracker`, whose views hold nothing of a plan.
`SHOW COLUMNS FROM placements` names a view's columns, which differ from the fields of `getPlan` where those are words
of the query language, such as `groupId` and `position`:

```json
{
  "project": "example",
  "body": {
    "text": "SELECT groupId, lane, position, reasonCode FROM placements WHERE lane = 'Core' ORDER BY position"
  }
}
```

The agent reads the events with `getPlanEvents`, from the revision it names:

```json
{
  "project": "example",
  "plan": "plan-20261210-1",
  "since": 1
}
```

Each event names its revision, time, maker, reason with code and text, subject and change. A page that is not the
last names `next`, the revision the agent passes as `since` for the following page; the last page has no `next`:

```json
{
  "events": [
    {
      "revision": 1,
      "at": "2026-12-10T18:28:00Z",
      "kind": "PLAN_STARTED",
      "maker": { "kind": "PERSON" },
      "reason": { "code": "RELEASED", "text": "The person released the plan's draft as a plan of its own." },
      "subject": "plan-20261210-1",
      "change": { "story": "ST1" }
    }
  ],
  "next": 2
}
```

A revision the planner no longer keeps is never an empty page: it is the planner's refusal `RevisionGone` with status
410, whose body names the oldest revision kept in `parameters.oldest`, and the agent reads on from there.

An agent in a Porelo task reads the plan the same way through its task socket, without naming the project: its
calls go to its own task's project. `listPlans` reads the plans of every project, so a task is not offered it.

A task is offered only the tools its start grants. A call of any other is refused as `OperationNotGranted`, and where
nothing is granted the tool `plannerStatus` says `NOT_GRANTED`.

## You want your agent to tell you what happened under a plan

You ask your agent: "What happened under the plan of project `example` since I last looked?"

The agent calls `getPlanReport`. Without `since` the report starts after the revision you last marked as read in the
Porelo window, or at the plan's start while you marked none:

```json
{
  "project": "example",
  "plan": "plan-20261210-1"
}
```

The planner answers the plan's events that belong to a group, each under it, such as `DECISION`, `LEFT_FOR_PERSON` or
`LANDED`. The last page also holds the tokens used, where they are known whole, and each story's ends:

```json
{
  "since": 8,
  "sinceAt": "2026-12-10T21:40:00Z",
  "revision": 10,
  "readTo": 7,
  "entries": [
    {
      "group": "LANDED",
      "event": {
        "revision": 9,
        "at": "2026-12-11T00:20:00Z",
        "kind": "WORK_LANDED",
        "maker": { "kind": "PLANNER" },
        "reason": { "code": "WORK_LANDED", "text": "An offer's work landed." },
        "subject": "7d1f4c52-0b1e-4f6a-9a57-2c1f0e6b8d34",
        "change": { "offer": "7d1f4c52-0b1e-4f6a-9a57-2c1f0e6b8d34", "story": "ST1" }
      }
    }
  ],
  "tokensUsed": 84000000,
  "stories": [
    {
      "story": "ST1",
      "baseline": { "at": "2026-12-10T18:28:00Z", "end": "2026-12-11T00:30:00Z" },
      "endByEstimates": "2026-12-11T00:20:00Z",
      "milestones": ["JOINED", "TASK_STARTED", "WORK_LANDED"]
    }
  ]
}
```

- **Pages**: a page that is not the last names `next`, which the agent passes as `since`. A revision no longer kept is
  the refusal `RevisionGone`, as for `getPlanEvents`.
- **Your mark stays**: reading the report never marks it as read. Only you do that, in the Porelo window.
- **In a Porelo task**: without `since` the report starts at the plan's start, never at your mark.

## You want your agent to compare the variants of a plan

A variant is a named set of a plan's inputs that you kept in the Porelo window, with the ends it gave each story then.
It is no plan: nothing of it runs. Keeping, removing and taking over a variant stay yours, and are no tools.

You ask your agent: "Which variant of the plan in project `example` ends story `ST1` first?" The agent calls
`getVariants`:

```json
{
  "project": "example",
  "plan": "plan-20261210-1"
}
```

The planner answers the variants ordered by name, here without the estimates and the calibration each also carries:

```json
{
  "variants": [
    {
      "name": "Two at once",
      "at": "2026-12-10T19:05:00Z",
      "revision": 3,
      "inputs": {
        "issueOrder": ["EX1"],
        "wip": 2,
        "end": "2026-12-11T06:28:00Z",
        "usage": { "tokens": 600000000 }
      },
      "ends": [{ "story": "ST1", "endByEstimates": "2026-12-10T23:30:00Z" }]
    }
  ]
}
```

A page that is not the last names `next`, the name the agent passes as `after`. The ends are those of the time the
variant was kept; for what it gives now, the agent passes the variant's `inputs` to `previewPlan`, with the plan's
revision in `seen`. A plan that ended has no variants and answers an empty list.

## You want your agent to check a draft before you release it

You ask your agent: "What keeps the draft in project `example` from being released, and when would its work end?"

The agent finds the draft's id with `getProjectPlans`, where its state is `DRAFT`, and calls `getDraft` with it:

```json
{
  "project": "example",
  "plan": "plan-20261211-1",
  "placements": false
}
```

The planner answers the draft's issues, its open checks, each with what settles it, and under `plan` the plan a release
now would start, placed in time. Without `"placements": false` that plan also names each issue's placement:

```json
{
  "id": "plan-20261211-1",
  "revision": 2,
  "issues": [{ "issue": "EX1", "story": "ST1" }],
  "checks": [{ "kind": "NOT_IN_BACKLOG", "issue": "EX1", "names": "Analyzed", "settles": ["LEAVE_OUT"] }],
  "plan": {
    "id": "plan-20261211-1",
    "state": "DRAFT",
    "revision": 2,
    "bounds": { "end": "2026-12-11T20:00:00Z", "tokens": 600000000 },
    "held": [],
    "stories": [
      {
        "story": "ST1",
        "baseline": { "at": "2026-12-11T08:00:00Z", "end": "2026-12-11T20:00:00Z" },
        "endByEstimates": "2026-12-11T08:45:00Z",
        "milestones": ["JOINED"]
      }
    ]
  }
}
```

Nothing of a draft runs, and no agent acts on it until you release it. A deleted draft stands in no list, and
`getDraft` answers it with `NoPlan`, status 404, as it does a plan that is no draft.

What an agent may be told instead of a plan:

| Refusal | Status | What it means |
|---|---|---|
| `PlansNeedHomeserver` | 403 | The Matrix homeserver is not installed on the planner's machine, or not completely. Every tool that reads or previews a plan answers it; the board's tools keep working. |
| `InstallationUnreadable` | 503 | The planner cannot read whether the homeserver is installed. |
| `NoPlan` | 404 | The project holds no such plan, or for `getDraft` no such draft. |

While the homeserver is being removed, the planner refuses your release of a draft in the Porelo window, and the draft
stays as it is. No tool releases a draft, so no agent gets that refusal.

## Its tools

Every planner operation marked for agents becomes a tool named by its operation id, with path and query parameters at
the top level and any request body under `body`. A tool that takes a file has `file` in place of `body`.

In detail: [The person's planner's operations](binding.md#the-persons-planners-operations)

The description of each tool opens with its group, `Group: tracker.` or `Group: plan.`, so an agent sees in the tool
list what a tool touches.

### Group `tracker`

These tools read and change issues and stories.

| Tool | What it does |
|---|---|
| `getWorkflow` | Read the project's workflow states, phases, and board faults. |
| `refreshProject` | Read the project's repositories now instead of waiting for the next poll. |
| `refreshItem` | Read one issue, or one story with its issues, anew from the tracker. |
| `listStories` | List a page of stories and their issues without descriptions. |
| `listFinishedStories` | List the stories closed as completed after a given day. |
| `createStory` | Create a story with new issues or from existing board issues. |
| `getStory` | Read one story with its description and issues. |
| `listStoryIssues` | List the issues belonging to one story. |
| `setStoryIssues` | Replace and reorder a story's issue list. |
| `setStoryText` | Update a story's title, text parts, and topic and platform labels. |
| `getIssue` | Read one issue with its text, sub-issues, and fields. |
| `setWorker` | Set who works on an issue. |
| `setIssueFields` | Update an issue's size, estimate, priority, and rank. |
| `setBlockedBy` | Set the list of issues blocking an issue. |
| `setIssueText` | Update an issue's title, named text parts, and topic and platform labels. |
| `comment` | Post a comment on an issue. |
| `attachFile` | Attach a file of the working folder to an issue or a story; not offered to a task. |
| `fetchAttachment` | Fetch one attached file: a small picture is shown, any other file is written. |
| `removeAttachment` | Take an attachment out of an issue's or a story's text; the file stays at the tracker. |
| `setPriority` | Set a story's priority. |
| `previewCorrection` | Preview what a warning's correction would change without saving. |
| `saveCorrection` | Save a previewed warning correction after confirmation. |
| `listIssues` | List board issues that do not belong to any story. |
| `createIssue` | Create a new issue in a project repository. |
| `addUnlistedIssue` | Add an existing unlisted open issue to the project board. |
| `getOutline` | Read a compact outline of stories and standalone issues on the board. |
| `getIssueParts` | Read one issue with its text split into editable parts. |
| `listBreaches` | List current breaches of the board's story rules. |
| `searchItems` | Find stories and issues whose title or text contains all given words. |
| `moveIssues` | Move multiple issues to target states, queuing every move the rules allow. |
| `getSave` | Read whether a queued save was saved, with its revision, refused or held, and why. |
| `applyBoardChange` | Create new issues and update existing ones in one batch call. |
| `setFieldsOfMany` | Update priority, size, and story across multiple issues and stories at once. |
| `queryTracker` | Ask the board a question over its views: issues, stories, blockers and breaches. |

### Group `plan`

These tools read plans, runs and the work rules. `proposeStoryWork` and `previewPlan` only preview. Only four change
anything, all in a running plan. `answerNeedsYou` and `reportTask` are for the plan's deputy, a task of the plan with
the right `decide`; `changePlanInputs` and `splitStory` are for its assistant, a task of the plan with the right
`plan`. When the answer to one of the four is lost, the agent sends the same call again with the same `seen`: it
counts once, and the planner answers what became of the first. A story and an issue name no run in their own answers:
`getStoryWork` reads a story's run, `getIssueWork` an issue's work, and `getProjectWork` both for the whole project.

| Tool | What it does |
|---|---|
| `proposeStoryWork` | Propose tasks and defaults for a story without starting work. |
| `getStoryWork` | Read the current work run and valid offers for a story. |
| `getIssueWork` | Read what the runs know of one issue: its reading rounds, its findings, whether a task works on it, and whether it asks the person. |
| `getProjectWork` | Read the project's running work: its tasks, the items that ask the person, and the work of each story and issue that has any. |
| `getWorkRules` | Read the project's work rules, one for each state work is started for, and their faults. |
| `queryPlans` | Ask the plans and runs a question over their views, such as `plan`, `placements` and `runs`. |
| `listPlans` | List every plan of every project, drafts among them; not offered to a task. |
| `getProjectPlans` | List the project's plans, drafts among them. |
| `getDraft` | Read a draft: its issues, its open checks, and its plan placed in time. |
| `getAnalysis` | Read an analysis with its agents, points and questions. |
| `getPlan` | Read one plan: bounds, stories with baselines and forecast ends, and optionally placements. |
| `getPlanEvents` | Read one plan's events from a revision on, page by page. |
| `getPlanReport` | Read what happened under one plan, grouped, with its usage and ends. |
| `getVariants` | Read the variants the person kept of a plan, each with its inputs and ends. |
| `previewPlan` | Preview a running plan under given inputs, which writes nothing. |
| `getPlanWork` | Read a running plan's work for its deputy: its runs, and the items that ask the person, with the answers allowed now. |
| `getPlanWatch` | Read what a plan's watch sees: the tasks at work, and those stalled, over their rounds or refused at the start. |
| `answerNeedsYou` | Answer, as the plan's deputy, an item that asks the person, with a reason. |
| `reportTask` | Report, as the plan's deputy, a task that is stalled, over its rounds or breaks a rule; the task is stopped or the person asked. |
| `changePlanInputs` | Change, as the plan's assistant, one input with a reason: what is left of an issue, a blocker for this plan alone, a lane's sub-agents or the WIP limit. |
| `splitStory` | Split, as the plan's assistant, a story of the plan into new issues within the bound the person set for it. |
