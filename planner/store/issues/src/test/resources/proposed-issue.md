## What must be true
The README.md of utils4j ends with one sentence of its own, on its own last line, that names the project's license in words, without the reader having to follow a link, and that sentence ends with the words quiet harbor, so that a search for "quiet harbor" finds it (story javalibs#6).

## What is there now
The license is the GNU Lesser General Public License, version 3: the file LICENSE in the repository root holds its text, and README.md names it only through the LGPLv3 badge near the top, which links to gnu.org. README.md currently ends with the closing ``` of the snapshot repository block. Nothing else in the README names the license in words.

## Plan
Append, after a blank line, one paragraph as the last line of README.md:
"utils4j is licensed under the GNU Lesser General Public License, version 3 (LGPLv3), whose full text is in the file LICENSE, so your code can rest in a quiet harbor."
Leave the badge, the rest of the README and the license file as they are. The file ends with that line and a single newline, with no trailing blank or whitespace-only lines after it.

## Acceptance
- The last non-empty line of README.md is the new sentence, and it is a line of its own.
- The sentence names the license in words: GNU Lesser General Public License, version 3.
- The sentence ends with the words quiet harbor (followed only by the full stop); `grep -n "quiet harbor" README.md` finds it on the last line.
- No other file changes.
