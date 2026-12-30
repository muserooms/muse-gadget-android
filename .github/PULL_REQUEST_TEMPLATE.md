<!--
Please write in English, and keep this template. A pull request without an agreed issue, or with boxes left open and no reason given, may be closed.
Not finished testing? Open it as a draft.
-->

## Issue

Closes #

## What changes

<!-- In your own words: what is different now, and why this way. A few sentences. -->

## How I tested it

| Device | Android version | What I did, and what happened |
| --- | --- | --- |
| | | |

## Use of AI

<!-- Which tool, and for what: code, tests, documents, this text. Write "None" if you did not use any. -->

## Checklist

**Agreed first**

- [ ] The issue above exists, and a maintainer agreed there to this change.
- [ ] This pull request does that one thing and nothing else.

**Tested for real**

- [ ] I ran this on a real device, paired with Muse, and used the change myself. Unit tests alone are not enough.
- [ ] What already worked still works: pairing, the control link and, if this touches it, a voice conversation.

**Read by a person**

- [ ] A person (me) has read every line of this change, also what an AI wrote.
- [ ] I can explain what it does and why, without asking an AI, and I will answer the review myself.
- [ ] No agent opened this pull request on its own.

**Ready to merge**

- [ ] `./gradlew test lint` passes, and new behavior has tests.
- [ ] The official Muse Gadget SDK has this feature. This library covers only what it has.
- [ ] It works as it does there, or `docs/conformance.md` says where it differs and why.
- [ ] I followed [AGENTS.md](https://github.com/muserooms/muse-gadget-android/blob/main/AGENTS.md), and the documents are updated.
- [ ] There are no tokens, names, phone numbers, serial numbers or addresses in the code, pictures and logs.

<!-- If a box does not apply, or you do not have the device, leave it open and say why here. -->
