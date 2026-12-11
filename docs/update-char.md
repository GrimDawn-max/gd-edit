# update-char

`update-char` brings items gd-edit made in line with a corrected roll engine.
You will most likely run it once, after upgrading to the release that brought
the December 2026 engine corrections. It is written so that it can do the same
job again if a future game update changes how items roll.

## Why it is needed

A save does not store an item's numbers. It stores what the item is, meaning its
base item, prefix, suffix and blacksmith bonus, plus a **seed**. The game works
the numbers out from the seed each time the item loads. gd-edit works them out
the same way, with its **roll engine**.

`make-char --max-rolls` and `find-seed` choose a seed by looking at what each
seed rolls. In December 2026 the engine was corrected against the game's own
tooltips: the order some stats are rolled in, armour on affixes, and damage on
off-hand affixes. A seed chosen as "the best" before that was chosen against
slightly wrong numbers. For some items it is no longer the best seed.

`update-char` finds those items and gives them the seed that is the best now.

!!! note "Only items gd-edit chose a seed for"
    Items that dropped in the game, or that you made with a random seed, are
    left exactly as they are. Their seed was never chosen for its roll, so there
    is nothing to put right.

## Running it

```
update-char          check the loaded character
update-char all      check every character in your save folder
```

Quit Grim Dawn first. The game keeps the character in memory and would save
over the change when you leave.

It checks every item the character is wearing, carrying in its bags and keeping
in its personal stash. The shared transfer stash is not checked.

An item that may need a new seed costs a full search of every seed, about
fifteen seconds, so a character made with `--max-rolls` takes a few minutes.
Items the engine change does not touch are checked in a moment.

The screen lists only the items with something to say: still the best roll, no
longer the best roll, or one that needs you. Items with nothing that rolls,
items the engine change does not touch, and items that were never a gd-edit
best roll are checked but not listed. Every item, listed or not, is in the
report written beside the save (see [the report](#the-report)).

## An example

This is a real run on a test character made with `make-char --max-rolls`.
Three items were added to its bags with the seeds the old engine rated best,
which is what `find-seed` would have given them before the correction:

```
> update-char

Checking TestUpdateChar...
  [14/47] Runecarver's Bloodbound Defender of the Void -- still the best roll
  [42/47] Thunderstruck Preserver War Axe -- no longer the best roll
  [43/47] Sapping Preserver Crest -- no longer the best roll
  [44/47] Mythical Demonslayer's Life-Ender -- no longer the best roll

3 items no longer roll as high as they can:

  Thunderstruck Preserver War Axe -- bag 1
    seed 226444296 -> 1345417155
                                                  as made      now    after
      + Offensive Ability                             100      100      100   [80-100]
      Electrocute Damage over 3 Seconds               189      189      189   [156-189]
      +% Lightning Damage                             163      163      163   [131-163]
      +% Electrocute Damage                           163      163      163   [131-163]
      +% Electrocute Duration                         151      151      151   [118-151]
      +% Stun Duration                                  -       37       43   [36-43]
      % Physical converted to Lightning                39       38       39   [31-39]

  Sapping Preserver Crest -- bag 1
    seed 12582913 -> 16777252
                                                  as made      now    after
      % Reduction to Enemy's Health (high end)          -       10       16   [8-16]
      % Reduction to Enemy's Health (low end)           -        7       11   [5-11]
      +% All Damage                                    48       50       67   [44-67]

  Mythical Demonslayer's Life-Ender -- bag 2
    seed 30887698 -> 56253964
                                                  as made      now    after
      + Offensive Ability                              74       74       74   [50-74]
      +% Casting Speed                                 18       18       18   [12-18]
      % Reduction to Enemy's Health (high end)          -        8        9   [7-9]
      % Reduction to Enemy's Health (low end)           -        8        9   [7-9]
      +% Vitality Damage                              305      260      305   [204-305]
      +% Bleeding Damage                              159      110      159   [106-159]
      +% Vitality Decay                               305      261      305   [204-305]

"as made" is what the item rolled when gd-edit chose its seed, "now" what
the same seed rolls with the corrected engine, "after" the new seed.
A - under "as made" is a stat the old engine did not roll at all.

Give these items their new seeds? The save is backed up first. [y/N]: y

TestUpdateChar: 47 items checked -- 3 given a new seed, 44 need nothing.
Report written to:
    .../save/main/_TestUpdateChar/gd-edit-update-char-2026-12-09-1456.txt
```

The pistol shows why this matters. It was made to roll +305% Vitality Damage,
but the same seed actually gives +260% in game. With its new seed it rolls 305
again. In game, every value on all three items then sat at the top of the range
the tooltip shows.

The three columns are:

- **as made**: the roll the item was chosen for.
- **now**: what the same seed actually gives in game.
- **after**: what the new seed gives.

The numbers are the ones the game's tooltip shows. Damage over time is the
total, "189 Electrocute Damage over 3 Seconds", as in game.

Answer anything but `y` and nothing is changed. The items are still listed in
the report.

Run it again and it reads its own log, so it knows those items are done. They
are no longer listed on screen; the report shows each as "already chosen with
the current engine":

```
TestUpdateChar: 47 items checked -- nothing to change.
```

On the same test character without the three added items, nothing changes. Of
its 17 items that roll, 16 roll exactly as they did before the correction. The
shield is the one item whose rolls did change, and its seed is still the best
one.

The last line says what happened to the items:

| wording | meaning |
|---|---|
| given a new seed | items that now roll as high as they can again |
| left as they were (you answered no) | items that need a new seed, but you said no |
| need you (see the report) | items it would not change by itself |
| need nothing | everything else: it doesn't roll, the change doesn't touch it, or its seed is still the best |

## Items it leaves to you

There are two kinds of item `update-char` lists but does not change:

- **Items made with `find-seed` minimums they no longer meet.** You picked one of
  several seeds that met your minimums. Picking again is your choice, not
  gd-edit's.
- **Items that roll near the top of every range but are not provably gd-edit's
  best roll.** It could be a lucky drop, or a `find-seed` result from before
  gd-edit kept a log. Changing it might replace an item you are happy with, so it
  is only reported.

Both go in the report (below). Each item comes with the steps to make it
again. A sample entry (the item and its minimum are made up):

```
These need you. gd-edit did not change them.

  Mythical Amatok's Step -- main bag (inventory-sacks/0/inventory-items/3)
    Made with find-seed minimums it no longer meets:
    1. find-seed Mythical Amatok's Step
    2. When asked, add exactly what the item has now:
       (no prefix, suffix, blacksmith or completion bonus -- press return at each)
    3. Choose 2 (set your own minimums) and enter the ones it was made with:
       Cold Damage                        85
    4. Note the seed of the result you want, then press return at "Create which
       one?" -- nothing needs creating, the item you have just needs that seed.
    5. set inventory-sacks/0/inventory-items/3/seed <the seed>
    6. write
```

## The report

Each run writes a report beside the save, named
`gd-edit-update-char-<date>.txt`. It says what was changed, lists the items that
need you with their steps, and ends with every item checked and what was found
for it -- including the ones the screen leaves out:

```
Every item checked:
  Mythical Mask of Infernal Truth -- equipped (slot 0) -- the engine change does not touch it
  Aether Crystal -- main bag -- nothing on it rolls
  Thunderstruck Preserver War Axe -- bag 1 -- no longer the best roll
  ...
```

## Undoing it

The save is backed up before anything is written, the same way `write` does it.
The backup is `player.gdc.bak1`, `.bak2` and so on, in the character's folder.
To go back, quit gd-edit, move `player.gdc` to the Trash, and rename the newest
backup to `player.gdc`.

## How it knows which items gd-edit made

From now on, every time gd-edit saves a character it adds a line to
`gd-edit-changes.log` in that character's save folder. Each line records what was
done, when, the gd-edit version and the engine in use. These actions are logged:

- `make-char --max-rolls` items
- `find-seed` results, with the minimums if you set any
- items created with `item` or `batch item`
- items whose seed or affixes were changed with `set`
- seeds replaced by `update-char`

When the log is there, `update-char` reads it. Characters saved before the log
existed have none, so each item is also rolled with the engine gd-edit used
before. A seed that was one of the three best of all 2,147,483,647 under that
engine almost certainly did not get there by chance. For an item with several
stats, a dropped item does that far less than once in a million times. Such an
item is treated as made by gd-edit.

The log is plain text, one entry per line, and is only ever added to:

```
{:time "2026-12-09T19:00:00Z" :gd-edit "0.2.600" :engine "ff3ba4f" :action :find-seed-max :item {:basename "records/items/gearfeet/d207_feet.dbr" :prefix-name "" :suffix-name "" :modifier-name "" :relic-bonus "" :seed 682475736}}
```

| field | meaning |
|---|---|
| `:time` | when the save was written |
| `:gd-edit` | the gd-edit version |
| `:engine` | the roll engine the seed was chosen against |
| `:action` | `:make-char-max`, `:find-seed-max`, `:find-seed-min` (with `:minimums`), `:created`, `:edited` or `:update-char` (with `:old-seed`) |
| `:item` | the fields that decide what the item rolls |

The game ignores the file. Deleting it does no harm, but `update-char` then has
to fall back on rolling items with the old engine.
