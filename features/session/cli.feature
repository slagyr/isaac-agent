Feature: Sessions Command
  `isaac sessions` is a management command; `isaac sessions list` lists stored conversation sessions.

  Background:
    Given default Grover setup
    And the isaac EDN file "config/crew/ketch.edn" exists with:
      | path | value |
      | model | grover |
      | soul | You are a pirate. |

  Scenario: sessions is registered and has help
    When isaac is run with "help sessions"
    Then the stdout contains "Usage: isaac sessions"
    And the exit code is 0

  Scenario: bare sessions shows management help
    When isaac is run with "sessions"
    Then the stdout contains "Usage: isaac sessions"
    And the stdout contains "Subcommands:"
    And the exit code is 0

  Scenario: sessions --help shows management help and lists subcommands
    When isaac is run with "sessions --help"
    Then the stdout contains "Usage: isaac sessions"
    And the stdout contains "Subcommands:"
    And the stdout contains "list"
    And the stdout contains "show"
    And the stdout contains "rename"
    And the stdout contains "migrate"
    And the stdout contains "cancel"
    And the exit code is 0

  Scenario: sessions set --help shows the set usage
    When isaac is run with "sessions set --help"
    Then the stdout contains "Usage: isaac sessions set <id>.<path> <value>"
    And the exit code is 0

  Scenario: sessions unset --help shows the unset usage
    When isaac is run with "sessions unset --help"
    Then the stdout contains "Usage: isaac sessions unset <id>.<path>"
    And the exit code is 0

  Scenario: sessions show --help shows the show usage
    When isaac is run with "sessions show --help"
    Then the stdout contains "Usage: isaac sessions show <id>"
    And the exit code is 0

  Scenario: sessions migrate --help shows the migrate usage
    When isaac is run with "sessions migrate --help"
    Then the stdout contains "Usage: isaac sessions migrate [session-id]"
    And the exit code is 0

  Scenario: sessions delete --help shows the delete usage
    When isaac is run with "sessions delete --help"
    Then the stdout contains "Usage: isaac sessions delete <id>"
    And the exit code is 0

  Scenario: sessions rename --help shows the rename usage
    When isaac is run with "sessions rename --help"
    Then the stdout contains "Usage: isaac sessions rename <old-id> <new-id>"
    And the exit code is 0

  # isaac-n9ez: in-place rename preserves crew/tags/tokens/transcript under the new key
  Scenario: rename moves an idle session to the new key, preserving its state
    Given the following sessions exist:
      | name | crew | tags               | total-tokens | last-input-tokens |
      | joe  | main | #{:project/x :wip} | 5000         | 5000              |
    When isaac is run with "sessions rename joe skipper"
    Then the exit code is 0
    And session "joe" does not exist
    When isaac is run with "sessions show skipper --json"
    Then the stdout JSON contains:
      | path         | value                |
      | key          | "skipper"            |
      | crew         | "main"               |
      | tags         | ["project/x", "wip"] |
      | total-tokens | 5000                 |
    And the exit code is 0

  # isaac-n9ez: refuse mid-turn rename so turn markers/transcripts stay consistent
  Scenario: renaming an in-flight session is refused, leaving it untouched
    Given the following sessions exist:
      | name | crew |
      | joe  | main |
    And session "joe" is in flight
    When isaac is run with "sessions rename joe skipper"
    Then the stderr contains "cannot rename in-flight session 'joe': a turn is in progress. Wait for it to finish or cancel it first."
    And the exit code is 1
    And session "skipper" does not exist
    When isaac is run with "sessions show joe --json"
    Then the exit code is 0

  # isaac-n9ez: collision must not clobber the target session
  Scenario: renaming onto an existing key is refused, clobbering nothing
    Given the following sessions exist:
      | name    | crew  |
      | joe     | main  |
      | skipper | ketch |
    When isaac is run with "sessions rename joe skipper"
    Then the stderr contains "cannot rename to 'skipper': a session with that key already exists."
    And the exit code is 1
    When isaac is run with "sessions show joe --json"
    Then the exit code is 0
    When isaac is run with "sessions show skipper --json"
    Then the stdout JSON contains:
      | path | value   |
      | crew | "ketch" |

  Scenario: sessions list shows one flat table sorted alphabetically with a CREW column
    Given the following sessions exist:
      | name         | crew  | total-tokens | last-input-tokens | updated-at          |
      | charlie-chat | main  | 778          | 778               | 2026-04-12T10:00:00 |
      | bravo-chat   | ketch | 12000        | 12000             | 2026-04-11T10:00:00 |
      | alpha-chat   | main  | 5000         | 5000              | 2026-04-12T15:00:00 |
    When isaac is run with "sessions list"
    Then the stdout matches:
      | pattern                                           |
      | SESSION .* AGE .* SIZE .* USED .* WINDOW .* PCT .* CREW |
      | alpha-chat\s+\S+\s+\d+B\s+5,000\s+32,768\s+\d+%\s+main |
      | bravo-chat\s+\S+\s+\d+B\s+12,000\s+32,768\s+\d+%\s+ketch |
      | charlie-chat\s+\S+\s+\d+B\s+778\s+32,768\s+\d+%\s+main |
    And the stdout does not contain "crew: main"
    And the stdout does not contain "crew: ketch"
    And the exit code is 0

  Scenario: sessions list shows each session's context mode in a CONTEXT column (isaac-ka10)
    The CONTEXT column replaces the retired POLICY column. It shows the
    context mode the session resolves to: its own override, else its crew's.
    Given the isaac EDN file "config/crew/ketch.edn" exists with:
      | path         | value |
      | context-mode | reset |
    And the following sessions exist:
      | name       | crew  | total-tokens | updated-at          |
      | alpha-chat | main  | 5000         | 2026-04-12T15:00:00 |
      | bravo-chat | ketch | 12000        | 2026-04-11T10:00:00 |
    And a session "delta-chat" exists with context-mode "reset"
    When isaac is run with "sessions list"
    Then the stdout matches:
      | pattern                                                      |
      | SESSION .* AGE .* SIZE .* USED .* WINDOW .* PCT .* CREW .* CONTEXT |
      | alpha-chat\s+.*\s+main\s+full                                   |
      | bravo-chat\s+.*\s+ketch\s+reset                                 |
      | delta-chat\s+.*\s+main\s+reset                                  |
    And the exit code is 0

  Scenario: sessions list --crew filters by current crew member
    Given the following sessions exist:
      | name         | crew  | total-tokens | updated-at           |
      | design-chat  | main  | 5000        | 2026-04-12T15:00:00 |
      | pirate-chat  | ketch | 12000       | 2026-04-11T10:00:00 |
    When isaac is run with "sessions list --crew ketch"
    Then the stdout matches:
      | pattern      |
      | pirate-chat  |
    And the stdout does not contain "design-chat"
    And the exit code is 0

  Scenario: sessions list with no sessions prints a message
    When isaac is run with "sessions list"
    Then the stdout contains "no sessions"
    And the exit code is 0

  Scenario: sessions list --crew with unknown crew member prints an error
    When isaac is run with "sessions list --crew nonexistent"
    Then the stderr contains "unknown crew"
    And the stderr contains "nonexistent"
    And the exit code is 1

  Scenario: sessions list output has aligned columns with a header row
    Given the following sessions exist:
      | name         | total-tokens | last-input-tokens | updated-at           |
      | design-chat  | 5000         | 5000              | 2026-04-12T15:00:00  |
      | review-chat  | 778          | 778               | 2026-04-12T10:00:00  |
      | pirate-chat  | 12000        | 12000             | 2026-04-11T10:00:00  |
    When isaac is run with "sessions list --crew main"
    Then the stdout matches:
      | pattern                                              |
      | SESSION .* AGE .* SIZE .* USED .* WINDOW .* PCT |
      | design-chat\s+\S+\s+\d+B\s+5,000\s+32,768\s+\d+% |
      | review-chat\s+\S+\s+\d+B\s+778\s+32,768\s+\d+% |
      | pirate-chat\s+\S+\s+\d+B\s+12,000\s+32,768\s+\d+% |

  Scenario: sessions show prints metadata for one session
    Given the following sessions exist:
      | name        | total-tokens | last-input-tokens | updated-at          |
      | design-chat | 5000         | 5000              | 2026-04-12T15:00:00 |
    And session "design-chat" has transcript:
      | type    | message.role | message.content     |
      | message | user         | Hello there         |
      | message | assistant    | Hi, how can I help? |
    When isaac is run with "sessions show design-chat"
    Then the exit code is 0
    And the stdout matches:
      | pattern                   |
      | Session Status            |
      | Crew .* main              |
      | Model .* echo \(grover\)  |
      | Session .* design-chat    |
      | Turns .* 2                |
      | Context .* 5,000 / 32,768 |
    And the stdout does not contain "Hello there"

  # isaac-wczf: the CLI path never boots modules, so the Tools count used to
  # read 0. run-show now activates the session crew's allow-listed tools and
  # reports the filtered count.
  Scenario: sessions show reports the session crew's allowed tool count
    Given the isaac EDN file "config/crew/toolsmith.edn" exists with:
      | path        | value           |
      | model       | grover          |
      | soul        | You fix things. |
      | tools.allow | fs/read,fs/write |
    And the following sessions exist:
      | name      | crew      |
      | workbench | toolsmith |
    When isaac is run with "sessions show workbench"
    Then the exit code is 0
    And the stdout matches:
      | pattern           |
      | Crew .* toolsmith |
      | Tools .* 2        |

  Scenario: sessions delete removes a session and its transcript
    Given the following sessions exist:
      | name        |
      | design-chat |
    And session "design-chat" has transcript:
      | type    | message.role | message.content |
      | message | user         | hi              |
    When isaac is run with "sessions delete design-chat"
    Then the exit code is 0
    And session "design-chat" does not exist
    And the isaac file "sessions/design-chat.jsonl" does not exist
    And the isaac file "sessions/main/design-chat/current.ednl" does not exist

  Scenario: sessions list output is colorized when --color always is set
    Given the following sessions exist:
      | name        | total-tokens | updated-at          |
      | design-chat | 28000        | 2026-04-12T15:00:00 |
    When isaac is run with "sessions list --color always"
    Then the stdout matches:
      | pattern               |
      | \x1b\[1m.*SESSION     |
      | design-chat.*\x1b\[   |

  Scenario: sessions list --no-color suppresses ANSI escapes
    Given the following sessions exist:
      | name        | total-tokens | updated-at          |
      | design-chat | 5000         | 2026-04-12T15:00:00 |
    When isaac is run with "sessions list --no-color"
    Then the stdout matches:
      | pattern    |
      | ^[^\x1b]*$ |
    And the stdout contains "design-chat"

  Scenario: sessions list USED shows last-turn context size, not cumulative billing
    Given the following sessions exist:
      | name   | total-tokens | last-input-tokens | updated-at          |
      | chatty | 1000000      | 5000              | 2026-04-12T15:00:00 |
    When isaac is run with "sessions list"
    Then the stdout matches:
      | pattern                              |
      | chatty\s+\S+\s+\d+B\s+5,000\s+32,768\s+\d+% |
    And the stdout does not contain "1,000,000"

  Scenario: sessions list SIZE comes from transcript bytes, not token usage
    Given the following sessions exist:
      | name         | total-tokens | last-input-tokens | updated-at          |
      | compact-chat | 1000000      | 5000              | 2026-04-12T15:00:00 |
      | roomy-chat   | 1000000      | 5000              | 2026-04-12T15:00:00 |
    And session "compact-chat" has transcript:
      | type    | message.role | message.content |
      | message | user         | hi              |
      | message | assistant    | ok              |
    And session "roomy-chat" has transcript:
      | type    | message.role | message.content                                            |
      | message | user         | Please inspect the session transcript footprint carefully. |
      | message | assistant    | I am measuring transcript size separately from tokens.     |
      | message | user         | Please inspect the session transcript footprint carefully. |
      | message | assistant    | I am measuring transcript size separately from tokens.     |
      | message | user         | Please inspect the session transcript footprint carefully. |
      | message | assistant    | I am measuring transcript size separately from tokens.     |
      | message | user         | Please inspect the session transcript footprint carefully. |
      | message | assistant    | I am measuring transcript size separately from tokens.     |
      | message | user         | Please inspect the session transcript footprint carefully. |
      | message | assistant    | I am measuring transcript size separately from tokens.     |
      | message | user         | Please inspect the session transcript footprint carefully. |
      | message | assistant    | I am measuring transcript size separately from tokens.     |
      | message | user         | Please inspect the session transcript footprint carefully. |
      | message | assistant    | I am measuring transcript size separately from tokens.     |
      | message | user         | Please inspect the session transcript footprint carefully. |
      | message | assistant    | I am measuring transcript size separately from tokens.     |
    When isaac is run with "sessions list"
    Then the stdout matches:
      | pattern                                                            |
      | SESSION .* AGE .* SIZE .* USED .* WINDOW .* PCT .* CREW            |
      | compact-chat\s+\S+\s+\d+B\s+5,000\s+32,768\s+\d+%\s+main |
      | roomy-chat\s+\S+\s+\d+(\.\d)?K\s+5,000\s+32,768\s+\d+%\s+main |
    And the stdout does not contain "1,000,000"

  Scenario: sessions output marks in-flight sessions with ✈️
    Given the following sessions exist:
      | name        | total-tokens | updated-at          |
      | design-chat | 5000         | 2026-04-12T15:00:00 |
      | pirate-chat | 12000        | 2026-04-11T10:00:00 |
    And the following model responses are queued:
      | type | content | model | wait |
      | text | working | echo  | true |
    When the user sends "more" on session "design-chat"
    And isaac is run with "sessions list"
    Then the stdout matches:
      | pattern          |
      | design-chat ✈️   |
    And the stdout does not contain "pirate-chat ✈️"
    When the turn ends on session "design-chat"

  Scenario: sessions --in-flight filters to in-flight sessions only
    Given the following sessions exist:
      | name        | total-tokens | updated-at          |
      | design-chat | 5000         | 2026-04-12T15:00:00 |
      | pirate-chat | 12000        | 2026-04-11T10:00:00 |
    And the following model responses are queued:
      | type | content | model | wait |
      | text | working | echo  | true |
    When the user sends "more" on session "design-chat"
    And isaac is run with "sessions list --in-flight"
    Then the stdout contains "design-chat"
    And the stdout does not contain "pirate-chat"
    When the turn ends on session "design-chat"

  Scenario: sessions --not-in-flight filters to idle sessions only
    Given the following sessions exist:
      | name        | total-tokens | updated-at          |
      | design-chat | 5000         | 2026-04-12T15:00:00 |
      | pirate-chat | 12000        | 2026-04-11T10:00:00 |
    And the following model responses are queued:
      | type | content | model | wait |
      | text | working | echo  | true |
    When the user sends "more" on session "design-chat"
    And isaac is run with "sessions list --not-in-flight"
    Then the stdout contains "pirate-chat"
    And the stdout does not contain "design-chat"
    When the turn ends on session "design-chat"

  Scenario: sessions --in-flight with --not-in-flight is an error
    When isaac is run with "sessions list --in-flight --not-in-flight"
    Then the exit code is 1
    And the stderr contains "mutually exclusive"

  Scenario: sessions cancel --help shows the cancel usage
    When isaac is run with "sessions cancel --help"
    Then the stdout contains "Usage: isaac sessions cancel <id>"
    And the exit code is 0

  Scenario: sessions cancel without an id is refused
    When isaac is run with "sessions cancel"
    Then the stdout contains "Usage: isaac sessions cancel <id>"
    And the exit code is 1

  Scenario: sessions cancel on an unknown session is refused
    When isaac is run with "sessions cancel ghost-ship"
    Then the stdout contains "session not found: ghost-ship"
    And the exit code is 1
    And no turn marker exists for session "ghost-ship"

  Scenario: sessions cancel on an idle session is refused
    Given the following sessions exist:
      | name | crew |
      | joe  | main |
    When isaac is run with "sessions cancel joe"
    Then the stderr contains "cannot cancel idle session 'joe': no turn is in progress."
    And the exit code is 1
    And no turn marker exists for session "joe"

  Scenario: sessions cancel stamps :cancelled on a live turn and returns without waiting
    Given the following sessions exist:
      | name        |
      | design-chat |
    And the LLM response is delayed by 30 seconds
    When the user sends "more" on session "design-chat"
    And isaac is run with "sessions cancel design-chat"
    Then the exit code is 0
    And a turn marker exists for session "design-chat" with:
      | key       | value |
      | cancelled | true  |
    When the turn ends on session "design-chat"
    Then session "design-chat" in-flight status is false

  Scenario: sessions cancel stamps :cancelled on an orphan marker
    Given the following sessions exist:
      | name    |
      | logbook |
    And a turn marker exists for session "logbook" referencing delivery "hail-9"
    When isaac is run with "sessions cancel logbook"
    Then the exit code is 0
    And a turn marker exists for session "logbook" with:
      | key       | value |
      | cancelled | true  |

  Scenario: sessions cancel on a marker the reader rejects reports unreadable
    Given the following sessions exist:
      | name     | crew      |
      | poisoned | cordelia  |
    And session "poisoned" has a turn marker the reader rejects
    When isaac is run with "sessions cancel poisoned"
    Then the exit code is 0
    And the stdout contains "unreadable poisoned"
    And the stdout does not contain "cancelled poisoned"
    And no turn marker exists for session "poisoned"

  # isaac-3mtu: cancel wrote the crew-less legacy marker path, so a live
  # crew-nested session cancelled silently — exit 0, no output, turn kept running.
  Scenario: sessions cancel stamps a live crew-nested session's marker and reports it
    Given the following sessions exist:
      | name        | crew     |
      | engine-room | scrapper |
    And a turn marker exists for session "engine-room" referencing delivery "hail-9"
    When isaac is run with "sessions cancel engine-room"
    Then the stdout contains "cancelled engine-room"
    And the exit code is 0
    And a turn marker exists for session "engine-room" with:
      | key       | value |
      | cancelled | true  |

  Scenario: repair-index restores listing metadata from old session files
    Given the session store uses the file implementation
    And the isaac file "sessions/main/legacy/session.edn" exists with:
      """
      {:id "legacy" :name "legacy" :crew "main" :title "Beacon watch" :origin {:kind :discord} :created-at "2026-06-27T17:49:00"}
      """
    And the isaac file "sessions/main/legacy/current.ednl" exists with:
      """
      {:type "message" :message {:role "user" :content "First light\nSecond line"}}
      """
    And the isaac file "sessions/index.edn" exists with:
      """
      {"legacy" {:id "legacy" :crew "main"}}
      """
    When isaac is run with "sessions repair-index"
    Then the exit code is 0
    And the isaac file "sessions/index.edn" EDN contains:
      | path                 | value          |
      | legacy.title         | Beacon watch   |
      | legacy.origin.kind   | :discord       |
      | legacy.preview       | First light    |

  Scenario: sessions list and show name a blocked session's reason (isaac-htix)
    A blocked session takes no turns until its :block is cleared, and
    finding one used to mean grepping session.edn files. The list grows a
    BLOCKED column naming the reason; show prints the block and when it
    happened.
    Given the following sessions exist:
      | name        | total-tokens | updated-at          | block.reason      | block.at             |
      | stuck-chat  | 5000         | 2026-04-12T15:00:00 | compaction-failed | 2026-04-12T15:05:00Z |
      | design-chat | 5000         | 2026-04-12T14:00:00 |                   |                      |
    When isaac is run with "sessions list"
    Then the stdout matches:
      | pattern                              |
      | SESSION .* BLOCKED                   |
      | stuck-chat\s+.*\s+compaction-failed  |
    And the stdout does not match:
      | pattern                        |
      | design-chat.*compaction-failed |
    When isaac is run with "sessions show stuck-chat"
    Then the stdout matches:
      | pattern                                            |
      | Blocked .* compaction-failed .* 2026-04-12T15:05   |
    And the exit code is 0

  Scenario: sessions list --since shows only sessions updated in the window (isaac-d3qj)
    Given the following sessions exist:
      | name       | crew | updated-at          |
      | alpha-chat | main | 2026-04-12T15:00:00 |
      | bravo-chat | main | 2026-04-10T10:00:00 |
    When isaac is run with "sessions list --since 2026-04-12T00:00:00Z"
    Then the stdout contains "alpha-chat"
    And the stdout does not contain "bravo-chat"
    And the exit code is 0
