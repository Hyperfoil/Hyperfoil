# Contributing guide

**Want to contribute? That's great!**

With this document we try to make that process easier, since every contribution, 
even the smaller ones, are more than welcome.

<!-- toc -->

- [Legal](#legal)
- [AI-Assisted Contributions](#ai-assisted-contributions)
- [Reporting an issue](#reporting-an-issue)
- [Setup](#setup)
    * [Code Style](#code-style)
        + [Eclipse Formatting](#eclipse-formatting-setup)
        + [IDEA Formatting](#idea-formatting-setup)
        + [Git Formatting](#git-formatting-setup)

## Legal

All original contributions to Hyperfoil are licensed under the
[Apache License](https://www.apache.org/licenses/LICENSE-2.0), version 2.0 or later, or, if another license is
specified as governing the file or directory being modified, such other license.

## AI-Assisted Contributions

You may use AI tools to assist your work, but we do not accept pull requests from AI bots or unreviewed
machine-generated submissions. Contributors remain fully responsible for everything they submit.

Specifically, we expect that:

- **You self-review your work:** Review every part of your contribution—code, tests, commit messages, documentation,
  and issue reports—before submitting, including curating any AI-generated output.
- **You understand every change:** Be able to explain every line of code you changed and discuss any issue or comment
  in detail.
- **Your submission matches project standards:** Ensure code and documentation follow Hyperfoil's existing conventions
  and [Code Style](#code-style).
- **No AI co-authors:** Do not list AI tools as co-authors in commits. Only human contributors can accept
  accountability and license contributions under the project's [license](#legal).
- **You explain the motivation:** Bug reports and pull requests must clearly state *why* the change matters, including
  its real-world impact rather than purely hypothetical cases.
- **You provide a concise summary:** Pull request descriptions must open with a concise summary at the top, preferably
  written by hand.

Maintainers may close non-compliant contributions without review, and repeat violators may be restricted from
contributing.

## Reporting an issue

This project uses GitHub issues to manage the issues. Open an issue directly in GitHub.

If you believe you found a bug, and it's likely possible, please indicate a way to reproduce it, what you are seeing and
what you would expect to see. Don't forget to indicate your Hyperfoil version and environment, e.g., Java version.

## Setup

### Code Style

Hyperfoil has a strictly enforced code style. Code formatting is done by the Eclipse code formatter, using the config
files found in the `config/` directory. By default, when you run `mvn install`, the code will
be formatted automatically. When submitting a pull request the CI build will fail if running the formatter results in
any code changes, so it is recommended that you always run a full Maven build before submitting a pull request.

If you want to run the formatting without doing a full build, you can run `mvn process-sources`.


#### Eclipse Formatting Setup

Open the *Preferences* window, and then navigate to _Java_ -> _Code Style_ -> _Formatter_. Click _Import_ and then
select the `eclipse-formatting.xml` file in the `config/` directory.

Next navigate to _Java_ -> _Code Style_ -> _Organize Imports_. Click _Import_ and select the `eclipse.importorder` file.

#### IDEA Formatting Setup

Open the _Preferences_ window (or _Settings_ depending on your edition), navigate to _Plugins_ and install
the [Adapter for Eclipse Code Formatter](https://plugins.jetbrains.com/plugin/6546-eclipse-code-formatter) from the
Marketplace.

Restart your IDE, open the *Preferences* (or *Settings*) window again and navigate to _Adapter for Eclipse Code
Formatter_ section on the left pane.

Select _Use Eclipse's Code Formatter_, then change the _Eclipse workspace/project folder or config file_ to point to the
`eclipse-formatting.xml` file in the `config/` directory. Make sure the _Optimize Imports_ box is
ticked. Then, select _Import Order from file_ and make it point to the `eclipse.importorder` file in the `config/` 
directory.

Next, disable wildcard imports:
navigate to _Editor_ -> _Code Style_ -> _Java_ -> _Imports_
and set _Class count to use import with '\*'_ to `999`. Do the same with _Names count to use static import with '\*'_.

#### Git Formatting Setup

If you want to be sure that the _formatting_ is properly executed before committing, you can make use of the `pre-commit` 
hook found in the `config/` directory. To automate it, just copy that file in the _git hooks_ directory by running 
`cp config/pre-commit .git/hooks/` from the root of this repository.
