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

## An example

This is a real run on a copy of a `make-char --max-rolls` test character. Three
items were added to its bag with the seeds the old engine rated best, which is
what `find-seed` would have given them before the correction:

```
> update-char
Checking TestMaxRoll...
  [1/47] Mythical Mask of Infernal Truth -- the engine change does not touch it
  [2/47] Conduit of Destructive Whispers -- the engine change does not touch it
  ...
  [14/47] Runecarver's Bloodbound Defender of the Void -- still the best roll
  ...
  [42/47] Thunderstruck Preserver War Axe -- no longer the best roll
  [43/47] Mythical Demonslayer's Life-Ender -- no longer the best roll
  [44/47] Sapping Preserver Crest -- no longer the best roll
  ...

3 items no longer roll as high as they can:

  Thunderstruck Preserver War Axe -- bag 1
  ...

  Mythical Demonslayer's Life-Ender -- bag 1
    seed 30887698 -> 56253964
                                          as made      now    after
      Offensive Ability                        74       74       74   [50-74]
      Casting Speed                            18       18       18   [12-18]
      Percent Current Life Max                  -        8        9   [7-9]
      Percent Current Life Min                  -        8        9   [7-9]
      Vitality Damage                         305      260      305   [204-305]
      Slow Bleeding Modifier                  159      110      159   [106-159]
      Vitality Decay Damage                   305      261      305   [204-305]
  ...

"as made" is what the item rolled when gd-edit chose its seed, "now" what
the same seed rolls with the corrected engine, "after" the new seed.
A - under "as made" is a stat the old engine did not roll at all.

Give these items their new seeds? The save is backed up first. [y/N]: y
Save file backed up to:
    .../save/main/_TestMaxRoll/player.gdc.bak2
Saving file:
    .../save/main/_TestMaxRoll/player.gdc

TestMaxRoll: checked 47, changed 3, skipped 44, needs manual find-seed 0
```

The pistol shows why this matters. It was made to roll 305 Vitality Damage, but
with the corrected engine the same seed gives 260. That is what the game has
been showing all along. With its new seed it rolls 305 again.

The three columns are:

- **as made**: the roll the item was chosen for.
- **now**: what the same seed actually gives in game.
- **after**: what the new seed gives.

Answer anything but `y` and nothing is changed. The items are still listed in
the report.

On the test character as it was made, without the three added items, the 17
items that roll were all fine. 16 roll exactly as they did before the
correction. The shield is the one item whose rolls did change, and its seed is
still the best one. So that run changes nothing.

The four counts at the end mean:

| count | meaning |
|---|---|
| checked | every item looked at |
| changed | items given a new seed |
| skipped | items left as they were, mostly because they did not need changing |
| needs manual find-seed | items it would not change by itself, listed in the report |

## Items it leaves to you

There are two kinds of item `update-char` lists but does not change:

- **Items made with `find-seed` minimums they no longer meet.** You picked one of
  several seeds that met your minimums. Picking again is your choice, not
  gd-edit's.
- **Items that roll near the top of every range but are not provably gd-edit's
  best roll.** It could be a lucky drop, or a `find-seed` result from before
  gd-edit kept a log. Changing it might replace an item you are happy with, so it
  is only reported.

Both go in a report file beside the save, named
`gd-edit-update-char-<date>.txt`. Each item comes with the steps to make it
again:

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

## Undoing it

The save is backed up before anything is written, the same way `write` does it.
The backup is `player.gdc.bak1`, `.bak2` and so on, in the character's folder.
To go back, quit gd-edit, delete `player.gdc`, and rename the newest backup to
`player.gdc`.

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
{:time "2026-12-09T19:00:00Z" :gd-edit "0.2.600" :engine "7ffa382" :action :find-seed-max :item {:basename "records/items/gearfeet/d207_feet.dbr" :prefix-name "" :suffix-name "" :modifier-name "" :relic-bonus "" :seed 682475736}}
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
