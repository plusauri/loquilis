# 0004: Reply processors turn what an agent wrote into things to act on

## Status

Accepted. First built in app 0.1.38: web links and local paths.

## The decision

Loquilis keeps every message, so it can read each reply for things a person can act on. A **reply processor** (`ReplyProcessor` in `loquilis-views`) is handed one stretch of a reply's text with one look, a code span whole, and returns spans. Each span carries actions, named as a menu says them (`ReplyAction`: one that asks the computer for something, or one that copies text). A span takes the link look. A click runs its first action, and a right-click lists all of them beside the selection's Copy.

The console runs `standardReplyProcessors`: `WebLinks`, then `LocalPaths`. A host sets `LibraryState.replyProcessors` to add its own, which suits bespoke consoles (0002): Tutilis could add plan and lesson links without Loquilis knowing what they are (0001). Where two spans overlap, the earlier processor's span is kept.

What an action asks of the computer goes through `Opener` (`SystemOpener` for real, a fake in tests), so a processor never calls the desktop itself and every test runs without opening anything.

## Local paths

- A path is shown as a link only when it exists: absolute, under home (`~/`), or relative to the conversation's workspace. A name the agent made up never looks clickable. At most 64 names are looked up on disk for one stretch of text.
- `File.kt:42` and `File.kt:42:7` carry a line and column. A click opens the file there in the editor. Without a line, a click opens the file in its default app (a folder opens in the file manager). The owner chose a click to open, 2026-12-21.
- The right-click menu offers Open, Open in the editor, Reveal in Finder (Reveal in Explorer on Windows, Show in folder elsewhere), Preview (Quick Look, Mac only, for pictures, PDFs, text and media; elsewhere Open already does it), Copy path, and Copy relative path inside the workspace.
- The editor is a setting from the start (`ConsoleSettings.editor`): VS Code, Cursor, IntelliJ IDEA, Zed, the file's default app, or a link a person writes with `{path}`, `{line}` and `{column}`.

## Trust

The agent writes these spans, so nothing opens unless a person clicks it. Links open only for schemes a browser or mail app handles (`http`, `https`, `mailto`, and bare `www.` read as `https`). A path outside the workspace gets no extra warning for now: it already had to exist on this computer, and the click is the person's own.

## How the menu is attached

Compose Desktop 1.11 still shows the older text menu (`ComposeFoundationFlags.isNewContextMenuEnabled` is false). That menu collects items from a `ContextMenuDataProvider` *outside* the `SelectionContainer`. Inside it, and through the newer `appendTextContextMenuComponents`, nothing is added. So `ReplyMenuArea` wraps the selection, and each `ReplyText` records the span under a right-click as the press arrives. `ReplyLinksWindowTest` fails if a Compose upgrade changes this.

## Not built yet

Ideas kept in the tracking todo: Run in Terminal for commands in code blocks, git refs and issue numbers, colored diffs, copying a table as TSV or Markdown, stack-trace frames that name only a file, and thumbnails of pictures the agent saved. The person's own messages are not read for spans yet.
