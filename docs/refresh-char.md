# refresh-char

`refresh-char` offers every item on a character its best roll, one item at a
time. It works on items that dropped in the game as well as items gd-edit made.

It is not the same as [update-char](update-char.md). `update-char` only puts
right items whose seed gd-edit chose, after the roll engine was corrected.
`refresh-char` looks at every item that rolls and asks you about each one that
could roll higher.

## What changes

A save stores an item as its base item, prefix, suffix and blacksmith bonus,
plus a **seed**. The seed decides where each stat lands in its range.
`refresh-char` changes only the seed. The item keeps its name, affixes and
blacksmith bonus, and gets the seed that puts its stats as high as they can go
together.

## Running it

```
refresh-char          check the loaded character
refresh-char all      check every character in your save folder
```

Quit Grim Dawn first. The game keeps the character in memory and would save
over the change when you leave.

It checks every item the character is wearing, carrying in its bags and keeping
in its personal stash. The shared transfer stash is not checked.

Only gear is offered: armour, jewellery, medals, weapons, shields, off-hands and
relics. Components, augments, Shattered Realm waystones, potions and quest items
are left as they are, even where something on them rolls.

Every item that rolls needs a full search of every seed, about fifteen seconds,
so a geared character can take up to 10 minutes. An item that appears more than once
is searched once.

## Choosing item by item

The screen lists only the items that **can roll higher**. Items already at their
best roll, items with nothing that rolls, and items that are not gear are
checked but not listed; the last line counts them, and the report lists every
item. Then each item that can roll higher is shown with its stats now and at its
best, and how far each is towards the top of every range:

```
  Thunderstruck Preserver War Axe -- bag 1
    seed 226444296 -> 1345417155   86% -> 100% of the way to the top
                                                      now     best
      + Offensive Ability                             100      100   [80-100]
      Electrocute Damage over 3 Seconds               189      189   [156-189]
      +% Stun Duration                                 37       43   [36-43]
      % Physical converted to Lightning                38       39   [31-39]
  Give it its best seed? [y/n/a/s]:
```

| answer | what it does |
|---|---|
| `y` | give this item its best seed |
| `n` | leave this item as it is |
| `a` | this item and every one after it |
| `s` | leave this item and every one after it |

The save is backed up before anything is written, the same way `write` does it,
and each change is recorded in `gd-edit-changes.log` beside the save.

## The report

Each run writes `gd-edit-refresh-char-<date>.txt` beside the save. It lists the
items given their best seed, the ones you left, and every item checked with what
was found for it.

## Undoing it

The save is backed up before anything is written. To undo a run, restore the
backup the same way as after `write`.
