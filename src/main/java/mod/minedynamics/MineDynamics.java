package mod.minedynamics;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.PlayerBlockBreakEvents;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.RedstoneTorchBlock;
import net.minecraft.block.TorchBlock;
import net.minecraft.entity.FallingBlockEntity;
import net.minecraft.entity.effect.StatusEffectInstance;
import net.minecraft.entity.effect.StatusEffects;
import net.minecraft.particle.ParticleTypes;
import net.minecraft.registry.Registries;
import net.minecraft.registry.tag.BlockTags;
import net.minecraft.registry.tag.FluidTags;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.random.Random;
import net.minecraft.world.World;

import java.util.*;

/**
 * Mine Dynamics. Вся логика работает ТОЛЬКО на сервере и ТОЛЬКО по событиям:
 * никаких сканов мира каждый тик. Тяжёлая работа идёт через очередь с бюджетом.
 */
public class MineDynamics implements ModInitializer {

	// ---- настройки (можно вынести в конфиг позже) ----
	static final int MAX_Y = 48;               // выше этой высоты напряжения породы нет
	static final float CRACK_CHANCE = 0.12f;   // шанс, что руда в глубине даст трещину
	static final float POCKET_CHANCE = 0.004f; // шанс вскрыть карман при копке камня
	static final int POCKET_MAX_Y = 16;        // карманы только глубоко
	static final int WORK_BUDGET = 6;          // макс. изменений блоков за тик
	static final int VEIN_LIMIT = 24;          // макс. блоков в одной жиле
	static final int COLLAPSE_LIMIT = 10;      // макс. падающих блоков за обвал
	static final int MAX_ACTIVE_CRACKS = 3;
	static final int MAX_GAS = 16;
	static final int MAX_LEAKS = 6;
	static final int LEAK_TICKS = 200;         // сколько секунд*20 бьёт вода
	static final int GAS_LIFETIME = 1200;      // газ рассеивается через 60 сек

	record Sched(long at, Runnable r) {}
	record Gas(ServerWorld w, BlockPos p, long expires) {}
	static final class Leak {
		final ServerWorld w; final BlockPos p; int left;
		Leak(ServerWorld w, BlockPos p, int left) { this.w = w; this.p = p; this.left = left; }
	}

	static long now = 0;
	static int activeCracks = 0;
	static long lastCrack = -1000;
	static final ArrayList<Sched> scheduled = new ArrayList<>();
	static final ArrayDeque<Runnable> work = new ArrayDeque<>();
	static final ArrayList<Gas> gases = new ArrayList<>();
	static final ArrayList<Leak> leaks = new ArrayList<>();

	@Override
	public void onInitialize() {
		PlayerBlockBreakEvents.AFTER.register((world, player, pos, state, be) -> {
			if (!(world instanceof ServerWorld sw) || player.isCreative()) return;
			onBreak(sw, pos, state);
		});

		// очистка при выходе из мира, чтобы состояние не переносилось в другой мир
		ServerLifecycleEvents.SERVER_STOPPED.register(server -> {
			scheduled.clear(); work.clear(); gases.clear(); leaks.clear();
			activeCracks = 0; lastCrack = -1000; now = 0;
		});

		ServerTickEvents.END_SERVER_TICK.register(server -> {
			now = server.getTicks();

			// 1) перенос наступивших отложенных задач в очередь работы
			if (!scheduled.isEmpty()) {
				Iterator<Sched> it = scheduled.iterator();
				while (it.hasNext()) {
					Sched s = it.next();
					if (s.at() <= now) { work.add(s.r()); it.remove(); }
				}
			}
			// 2) бюджет: не больше N задач за тик -> стабильный TPS/FPS
			for (int i = 0; i < WORK_BUDGET && !work.isEmpty(); i++) {
				try { work.poll().run(); } catch (Exception ignored) {}
			}
			// 3) редкий опрос газа и утечек (раз в 10 тиков)
			if (now % 10 == 0) { pollGas(); pollLeaks(); }
		});
	}

	// ---------- события ----------

	static boolean isOre(BlockState s) {
		return Registries.BLOCK.getId(s.getBlock()).getPath().endsWith("_ore");
	}

	static void later(int ticks, Runnable r) { scheduled.add(new Sched(now + ticks, r)); }

	static void onBreak(ServerWorld sw, BlockPos pos, BlockState state) {
		int y = pos.getY();
		Random rnd = sw.getRandom();

		if (y <= MAX_Y && isOre(state)) {
			if (rnd.nextFloat() < CRACK_CHANCE && activeCracks < MAX_ACTIVE_CRACKS && now - lastCrack > 100) {
				startCrack(sw, pos, state.getBlock());
			}
		} else if (y <= POCKET_MAX_Y && state.isIn(BlockTags.BASE_STONE_OVERWORLD)
				&& rnd.nextFloat() < POCKET_CHANCE) {
			if (rnd.nextBoolean()) openGas(sw, pos); else openAquifer(sw, pos);
		}
	}

	// ---------- трещины и обвалы ----------

	static void startCrack(ServerWorld sw, BlockPos origin, Block oreBlock) {
		// собираем жилу (BFS), только в загруженных чанках
		ArrayList<BlockPos> vein = new ArrayList<>();
		ArrayDeque<BlockPos> q = new ArrayDeque<>();
		HashSet<BlockPos> seen = new HashSet<>();
		q.add(origin); seen.add(origin);
		while (!q.isEmpty() && vein.size() < VEIN_LIMIT) {
			BlockPos c = q.poll();
			for (net.minecraft.util.math.Direction d : net.minecraft.util.math.Direction.values()) {
				BlockPos n = c.offset(d);
				if (seen.add(n) && sw.isChunkLoaded(n) && sw.getBlockState(n).isOf(oreBlock)) {
					vein.add(n); q.add(n);
				}
			}
		}
		if (vein.isEmpty()) return; // одиночная руда - без обвала

		activeCracks++;
		lastCrack = now;
		sw.playSound(null, origin, SoundEvents.BLOCK_DEEPSLATE_BREAK, SoundCategory.BLOCKS, 1.6f, 0.5f);
		sw.spawnParticles(ParticleTypes.POOF, origin.getX() + .5, origin.getY() + .5, origin.getZ() + .5,
				12, .6, .6, .6, 0.02);

		// через ~2 секунды жила сыплется
		later(40, () -> {
			sw.playSound(null, origin, SoundEvents.BLOCK_GRAVEL_BREAK, SoundCategory.BLOCKS, 1.4f, 0.6f);
			for (BlockPos p : vein) {
				work.add(() -> {
					if (sw.isChunkLoaded(p) && sw.getBlockState(p).isOf(oreBlock)) sw.breakBlock(p, true);
				});
			}
			// затем обвал потолка
			later(40 + vein.size() / WORK_BUDGET * 1 + 10, () -> {
				collapse(sw, origin);
				activeCracks--;
			});
		});
	}

	static boolean isSupport(BlockState s) {
		return s.isIn(BlockTags.LOGS) || s.isIn(BlockTags.PLANKS) || s.isIn(BlockTags.FENCES);
	}

	static void collapse(ServerWorld sw, BlockPos origin) {
		// считаем подпорки рядом (один раз на событие, не каждый тик)
		int supports = 0;
		for (BlockPos p : BlockPos.iterate(origin.add(-3, -2, -3), origin.add(3, 4, 3))) {
			if (sw.isChunkLoaded(p) && isSupport(sw.getBlockState(p))) supports++;
		}
		if (supports >= 2) {
			sw.playSound(null, origin, SoundEvents.BLOCK_WOOD_HIT, SoundCategory.BLOCKS, 1.2f, 0.7f);
			sw.spawnParticles(ParticleTypes.POOF, origin.getX() + .5, origin.getY() + 2, origin.getZ() + .5,
					8, .8, .3, .8, 0.01);
			return; // подпорки выдержали
		}

		sw.playSound(null, origin, SoundEvents.ENTITY_GENERIC_EXPLODE, SoundCategory.BLOCKS, 0.7f, 0.6f);
		int count = 0;
		for (int dx = -2; dx <= 2 && count < COLLAPSE_LIMIT; dx++) {
			for (int dz = -2; dz <= 2 && count < COLLAPSE_LIMIT; dz++) {
				for (int dy = 1; dy <= 4; dy++) {
					BlockPos p = origin.add(dx, dy, dz);
					if (!sw.isChunkLoaded(p)) break;
					BlockState s = sw.getBlockState(p);
					if (s.isAir() || s.getHardness(sw, p) < 0 || !s.getFluidState().isEmpty()) continue;
					if (isSupport(s)) break;
					count++;
					work.add(() -> {
						BlockState cur = sw.getBlockState(p);
						if (cur.isAir() || cur.getHardness(sw, p) < 0) return;
						FallingBlockEntity e = FallingBlockEntity.spawnFromBlock(sw, p, cur);
						e.setHurtEntities(2.0f, 20);
					});
					break; // по одному блоку на колонну: потолок "проседает"
				}
			}
		}
	}

	// ---------- газовый карман ----------

	static void openGas(ServerWorld sw, BlockPos pos) {
		if (gases.size() >= MAX_GAS) return;
		gases.add(new Gas(sw, pos, now + GAS_LIFETIME));
		sw.playSound(null, pos, SoundEvents.BLOCK_FIRE_EXTINGUISH, SoundCategory.BLOCKS, 1.0f, 0.5f);
		sw.spawnParticles(ParticleTypes.SMOKE, pos.getX() + .5, pos.getY() + .5, pos.getZ() + .5,
				20, 1.0, 1.0, 1.0, 0.01);
		dizzyNearby(sw, pos, 6);
	}

	static void dizzyNearby(ServerWorld sw, BlockPos pos, int radius) {
		double r2 = radius * radius;
		for (ServerPlayerEntity pl : sw.getPlayers()) {
			if (pl.squaredDistanceTo(pos.getX() + .5, pos.getY() + .5, pos.getZ() + .5) <= r2) {
				pl.addStatusEffect(new StatusEffectInstance(StatusEffects.NAUSEA, 120, 0, true, false));
			}
		}
	}

	static boolean isOpenFire(BlockState s) {
		if (s.isIn(BlockTags.FIRE)) return true;
		if (s.getFluidState().isIn(FluidTags.LAVA)) return true;
		return s.getBlock() instanceof TorchBlock && !(s.getBlock() instanceof RedstoneTorchBlock);
	}

	static void pollGas() {
		if (gases.isEmpty()) return;
		Iterator<Gas> it = gases.iterator();
		while (it.hasNext()) {
			Gas g = it.next();
			if (g.expires() <= now) { it.remove(); continue; }
			ServerWorld sw = g.w();
			if (!sw.isChunkLoaded(g.p())) continue;
			boolean ignite = false;
			for (BlockPos p : BlockPos.iterate(g.p().add(-2, -2, -2), g.p().add(2, 2, 2))) {
				if (sw.isChunkLoaded(p) && isOpenFire(sw.getBlockState(p))) { ignite = true; break; }
			}
			if (ignite) {
				it.remove();
				sw.createExplosion(null, g.p().getX() + .5, g.p().getY() + .5, g.p().getZ() + .5,
						3.5f, World.ExplosionSourceType.TNT);
			} else {
				dizzyNearby(sw, g.p(), 3); // стоишь рядом - плывёт экран
			}
		}
	}

	// ---------- водоносный слой ----------

	static void openAquifer(ServerWorld sw, BlockPos pos) {
		if (leaks.size() >= MAX_LEAKS) return;
		// предупреждение: сначала капает и журчит, потом прорыв
		sw.playSound(null, pos, SoundEvents.BLOCK_POINTED_DRIPSTONE_DRIP_WATER, SoundCategory.BLOCKS, 1.5f, 0.6f);
		sw.spawnParticles(ParticleTypes.FALLING_WATER, pos.getX() + .5, pos.getY() + .9, pos.getZ() + .5,
				10, .3, .2, .3, 0.0);
		later(25, () -> {
			if (!sw.isChunkLoaded(pos) || leaks.size() >= MAX_LEAKS) return;
			leaks.add(new Leak(sw, pos, LEAK_TICKS));
			sw.setBlockState(pos, Blocks.WATER.getDefaultState());
			sw.playSound(null, pos, SoundEvents.ENTITY_GENERIC_SPLASH, SoundCategory.BLOCKS, 1.5f, 0.7f);
		});
	}

	static void pollLeaks() {
		if (leaks.isEmpty()) return;
		Iterator<Leak> it = leaks.iterator();
		while (it.hasNext()) {
			Leak l = it.next();
			l.left -= 10;
			if (l.left <= 0 || !l.w.isChunkLoaded(l.p)) { it.remove(); continue; }
			// подпитываем источник: давление держится, дальше течёт ванильная вода
			if (!l.w.getBlockState(l.p).getFluidState().isStill()) {
				l.w.setBlockState(l.p, Blocks.WATER.getDefaultState());
			}
			l.w.spawnParticles(ParticleTypes.SPLASH, l.p.getX() + .5, l.p.getY() + .5, l.p.getZ() + .5,
					6, .3, .3, .3, 0.1);
		}
	}
}
