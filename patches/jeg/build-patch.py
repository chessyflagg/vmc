from pathlib import Path
import hashlib, os, re, subprocess, zipfile, difflib, json
root=Path(__file__).resolve().parent
deps=Path(os.environ['VMC_JEG_DEPS'])
original=deps/'SF_JustEnoughGuide2.1.78.jar'
sha=lambda p:hashlib.sha256(p.read_bytes()).hexdigest()

# Pinned upstream inputs (SF_JustEnoughGuide official tag v2.1.78, GPL-3.0-only)
ORIGINAL_SHA='4a82fc85365c140283a98ebeb89ae3ae41ad563f7f2728acffeddfb358eaed8d'
OFFICIAL_SOURCE_SHA='c33479ce8145ec13f12dd1a4590eb0e3977e6dce7ec237b195e43efe5b95923d'
EXTRA_SHAS={
    'fastutil-8.5.19.jar':'c767a6bdcb7cb52fe1315ca1f4891389a75e63b2a15a6629865d7740dd3a8cf2',
    'error_prone_annotations-2.52.0.jar':'24822b246a2da324006fc5a1c940b1d2cf9cd716e530155c39fea695d5ab01c4',
    'checker-qual-3.49.5.jar':'508c83c62c344f6f7ee28f47b88a8797d6116d043bfd1ca0576c828dd1df2880',
}
assert sha(original)==ORIGINAL_SHA
assert sha(root/'RecipeCompletionUtils.java')==OFFICIAL_SOURCE_SHA
for n,d in EXTRA_SHAS.items():
    assert sha(root/n)==d,n

# Downloaded official RecipeCompletionUtils.java is never edited; all fixes are replacements here.
source=(root/'RecipeCompletionUtils.java').read_text(encoding='utf-8')
old="""        BlockMenu blockMenu = session.getMenu();
        boolean unordered = session.isUnordered();
        int[] ingredientSlots = session.getIngredientSlots();
        return ItemSource.completeRecipeWithGuide(session, ContainerInteractor.slimefun(blockMenu, unordered, ingredientSlots));"""
new="""        if (session == null || session.getPlayer() == null || session.getEvent() == null
                || session.isExpired() || !session.getPlayer().isOnline()
                || !org.bukkit.Bukkit.isPrimaryThread()) return false;
        var player = session.getPlayer();
        var block = session.getBlock();
        if (block == null || !block.getWorld().equals(player.getWorld())
                || !block.getWorld().isChunkLoaded(block.getX() >> 4, block.getZ() >> 4)
                || !Slimefun.getProtectionManager().hasPermission(player, block.getLocation(), Interaction.INTERACT_BLOCK)) return false;
        var item = session.getSlimefunItem();
        if (item != null && !item.canUse(player, false)) return false;
        BlockMenu blockMenu = session.getMenu();
        boolean unordered = session.isUnordered();
        int[] ingredientSlots = session.getIngredientSlots();
        if (ingredientSlots == null || ingredientSlots.length == 0) return false;
        if (blockMenu != null) {
            if (StorageCacheUtils.getMenu(block.getLocation()) != blockMenu) return false;
            for (int slot : ingredientSlots) if (slot < 0 || slot >= blockMenu.getSize()) return false;
            return ItemSource.completeRecipeWithGuide(session, ContainerInteractor.slimefun(blockMenu, unordered, ingredientSlots));
        }
        var inventory = session.getInventory();
        if (inventory == null || !(block.getState() instanceof Container container)
                || StorageCacheUtils.getMenu(block.getLocation()) != null) return false;
        var current = container.getInventory();
        if (!current.equals(inventory)) return false;
        for (int slot : ingredientSlots) if (slot < 0 || slot >= current.getSize()) return false;
        return ItemSource.completeRecipeWithGuide(session, ContainerInteractor.vanilla(current, unordered, ingredientSlots));"""
assert source.count(old)==1
patched=source.replace(old,new)

# Fix ordered maxCraftable: index-to-index alignment, skip blank/unsupported choices.
# Also guard null inputs, skip unsupported templates in unordered batch, and only return >=1
# from maxCraftableUnordered when 1 set actually fits.
old2="""        if (unordered) {
            int freeSlots = 0;"""
new2="""        if (ingredientSlots == null || choices == null) return IntObjectPair.of(0, Map.of());
        if (unordered) {
            int freeSlots = 0;"""
assert source.count(old2)==1
patched=patched.replace(old2,new2)

old3="""            Map<ItemStack, Integer> batchMap = new HashMap<>();
            for (var choice : choices) {
                if (choice == null) continue;
                var stack = toItemStacks(choice).getFirst();
                batchMap.compute(StackUtils.getAsQuantity(stack, 1), (k, v) -> v == null ? stack.getAmount() : v + stack.getAmount());
            }
            List<ItemStack> batch = batchMap.entrySet().stream().map(e -> StackUtils.getAsQuantity(e.getKey(), e.getValue())).toList();
            maxTimes = Math.min(maxTimes, maxCraftableUnordered(batch, leftCapacity, freeSlots, maxTimes));
            return IntObjectPair.of(maxTimes, leftCapacitySlots);
        } else {
            // ordered recipe
            for (var slot : ingredientSlots) {
                ItemStack stack = interactor.getExistingStack(slot);
                for (var choice : choices) {
                    var template = toItemStacks(choice).getFirst();
                    if (stack != null && stack.getType() != Material.AIR) {
                        if (!StackUtils.itemsMatch(stack, template) || stack.getAmount() >= template.getMaxStackSize()) {
                            // 无法放置
                            return IntObjectPair.of(0, Map.of());
                        }

                        // stack maybe overstacked
                        maxTimes = Math.min(maxTimes, Math.max(0, template.getMaxStackSize() - stack.getAmount()) / template.getAmount());
                    }
                }
            }
            // ItemSource reads this map before pushing ingredients, including ordered recipes.
            return IntObjectPair.of(maxTimes, Map.of());
        }"""
new3="""            Map<ItemStack, Integer> batchMap = new HashMap<>();
            for (var choice : choices) {
                var template = firstTemplate(choice);
                if (template == null) continue;
                batchMap.compute(StackUtils.getAsQuantity(template, 1), (k, v) -> v == null ? template.getAmount() : v + template.getAmount());
            }
            List<ItemStack> batch = batchMap.entrySet().stream().map(e -> StackUtils.getAsQuantity(e.getKey(), e.getValue())).toList();
            maxTimes = Math.min(maxTimes, maxCraftableUnordered(batch, leftCapacity, freeSlots, maxTimes));
            return IntObjectPair.of(maxTimes, leftCapacitySlots);
        } else {
            // ordered recipe: align ingredientSlots[i] with choices[i], skipping blank/unsupported choices
            int count = Math.min(ingredientSlots.length, choices.size());
            for (int i = 0; i < count; i++) {
                var template = firstTemplate(choices.get(i));
                if (template == null) continue;
                ItemStack stack = interactor.getExistingStack(ingredientSlots[i]);
                if (stack == null || stack.getType() == Material.AIR) continue;
                if (!StackUtils.itemsMatch(stack, template) || stack.getAmount() >= template.getMaxStackSize()) {
                    // 无法放置
                    return IntObjectPair.of(0, Map.of());
                }

                // stack maybe overstacked
                maxTimes = Math.min(maxTimes, Math.max(0, template.getMaxStackSize() - stack.getAmount()) / template.getAmount());
            }
            // ItemSource reads this map before pushing ingredients, including ordered recipes.
            return IntObjectPair.of(maxTimes, Map.of());
        }"""
assert source.count(old3)==1
patched=patched.replace(old3,new3)

old4="""        return switch (choice) {
            case RecipeChoice.MaterialChoice mt -> mt.getChoices().stream().map(ItemStack::new).toList();
            case RecipeChoice.ExactChoice ex -> ex.getChoices();
            case null, default -> Collections.emptyList();
        };
    }
"""
new4="""        return switch (choice) {
            case RecipeChoice.MaterialChoice mt -> mt.getChoices().stream().map(ItemStack::new).toList();
            case RecipeChoice.ExactChoice ex -> ex.getChoices();
            case null, default -> Collections.emptyList();
        };
    }

    private static @Nullable ItemStack firstTemplate(@Nullable RecipeChoice choice) {
        var stacks = toItemStacks(choice);
        if (stacks.isEmpty()) return null;
        ItemStack template = stacks.getFirst();
        if (template == null || template.getType() == Material.AIR || template.getAmount() <= 0) return null;
        return template;
    }
"""
assert source.count(old4)==1
patched=patched.replace(old4,new4)

old5="""        long lo = 1;
        long best = 1;"""
new5="""        long lo = 1;
        long best = 0;"""
assert source.count(old5)==1
patched=patched.replace(old5,new5)

src=root/'patched-src'/'com'/'balugaq'/'jeg'/'utils'/'RecipeCompletionUtils.java'
src.parent.mkdir(parents=True,exist_ok=True);src.write_text(patched,encoding='utf-8')
patch_text=''.join(difflib.unified_diff(source.splitlines(True),patched.splitlines(True),fromfile='a/src/main/java/com/balugaq/jeg/utils/RecipeCompletionUtils.java',tofile='b/src/main/java/com/balugaq/jeg/utils/RecipeCompletionUtils.java'))
(root/'JEG-2.1.78-p4.patch').write_text(patch_text,encoding='utf-8')
extra=[root/'fastutil-8.5.19.jar',root/'error_prone_annotations-2.52.0.jar',root/'checker-qual-3.49.5.jar']
dep_jars=sorted(deps.glob('*.jar'))
classpath=os.pathsep.join(map(str,[*dep_jars,*extra]))
classes=root/'classes';classes.mkdir(exist_ok=True)
subprocess.run([os.environ.get('JAVAC','javac'),'-encoding','UTF-8','-proc:none','-cp',classpath,'-d',str(classes),str(src)],check=True)
output=root/'SF_JustEnoughGuide2.1.78-p4-fix.jar'
name='com/balugaq/jeg/utils/RecipeCompletionUtils.class'
with zipfile.ZipFile(original) as zin,zipfile.ZipFile(output,'w') as zout:
    for info in zin.infolist():
        b=zin.read(info)
        if info.filename==name: b=(classes/name).read_bytes()
        if info.filename=='plugin.yml':
            assert len(re.findall(rb'(?m)^version:.*2\.1\.78.*$',b))==1
            b=re.sub(rb'(?m)^(version:.*)2\.1\.78',rb'\g<1>2.1.78-p4-fix',b, count=1)
        zout.writestr(info,b)
with zipfile.ZipFile(original) as a,zipfile.ZipFile(output) as b:
    assert a.namelist()==b.namelist()
    changed=[n for n in a.namelist() if a.read(n)!=b.read(n)]
    assert set(changed)=={name,'plugin.yml'},changed
    assert b'version: 2.1.78-p4-fix' in b.read('plugin.yml')
    print(b.read('plugin.yml').decode().splitlines()[:5])
manifest={
    'upstream':'SF_JustEnoughGuide v2.1.78 (https://github.com/wickidcow/SF_JustEnoughGuide)',
    'license':'GPL-3.0-only',
    'original_sha256':sha(original),
    'official_source_sha256':sha(root/'RecipeCompletionUtils.java'),
    'patch_sha256':sha(root/'JEG-2.1.78-p4.patch'),
    'candidate_sha256':sha(output),
    'changed_entries':changed,
    'compile_dependencies':{p.name:sha(p) for p in extra},
    'compile_classpath_sha256':{p.name:sha(p) for p in dep_jars},
}
(root/'manifest.json').write_text(json.dumps(manifest,indent=2),encoding='utf-8'); print(json.dumps(manifest,indent=2))
