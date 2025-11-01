package com.fribbels;

import com.fribbels.core.StatCalculator;
import com.fribbels.db.ArtifactStatsDb;
import com.fribbels.db.BaseStatsDb;
import com.fribbels.db.HeroDb;
import com.fribbels.db.ItemDb;
import com.fribbels.enums.Gear;
import com.fribbels.enums.HeroFilter;
import com.fribbels.enums.StatType;
import com.fribbels.handler.HeroesRequestHandler;
import com.fribbels.handler.ItemsRequestHandler;
import com.fribbels.model.AugmentedStats;
import com.fribbels.model.BaseStats;
import com.fribbels.model.BonusStats;
import com.fribbels.model.Hero;
import com.fribbels.model.HeroSkills;
import com.fribbels.model.HeroStats;
import com.fribbels.model.Item;
import com.fribbels.model.MergeHero;
import com.fribbels.model.SkillData;
import com.fribbels.model.Stat;
import com.fribbels.request.ItemsRequest;
import com.fribbels.request.MergeRequest;
import com.google.common.collect.ImmutableList;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.Reader;
import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 该测试类用于模拟前端导入流程，将 gears.txt 中的装备写入到内存中的 ItemDb，并尝试补全英雄信息。
 * 如果最终 HeroDb 中仍然没有英雄数据，会在日志中输出原因说明，方便定位问题。
 */
public class ImportGearsTest {

    private static final Gson GSON = new GsonBuilder().create();

    private BaseStatsDb baseStatsDb;
    private HeroDb heroDb;
    private ItemDb itemDb;
    private ItemsRequestHandler itemsRequestHandler;
    private Map<String, HeroDataEntry> heroDataByName;

    @BeforeEach
    public void setUp() throws Exception {
        // 初始化基础数据库对象，与正式后端保持一致
        baseStatsDb = new BaseStatsDb();
        heroDb = new HeroDb(baseStatsDb);
        itemDb = new ItemDb(heroDb);

        final HeroesRequestHandler heroesRequestHandler = new HeroesRequestHandler(
                heroDb,
                baseStatsDb,
                new ArtifactStatsDb(),
                itemDb,
                new StatCalculator()
        );
        itemsRequestHandler = new ItemsRequestHandler(itemDb, heroDb, baseStatsDb, heroesRequestHandler);

        // 从 herodata.json 读取英雄基础数值，用于给后续创建的英雄补全技能与面板
        final Path heroDataPath = Paths.get("herodata.json");
        loadHeroBaseStats(heroDataPath);
    }

    @Test
    public void shouldImportGearFileIntoDatabase() throws Exception {
        final Path gearFilePath = resolveGearFile();
        assertNotNull(gearFilePath, "未找到 gears.txt/gear.txt，无法执行导入用例");

        final GearFilePayload payload = readGearFile(gearFilePath);
        final List<Item> items = new ArrayList<>(payload.items == null ? Collections.emptyList() : payload.items);

        // 将截图导出的裸数据补充成后端能够计算的格式
        items.forEach(this::augmentItemStats);

        itemsRequestHandler.setItems(ItemsRequest.builder().items(items).build());
        assertEquals(items.size(), itemDb.getAllItems().size(), "导入后的装备数量必须与文件一致");

        // 将 heroes 数组转换为后端可识别的 MergeHero 结构，模拟前端的 mergeHeroes 行为
        final List<MergeHero> mergeHeroes = convertHeroes(payload.heroes);
        if (!mergeHeroes.isEmpty()) {
            itemsRequestHandler.mergeHeroes(MergeRequest.builder()
                    .items(items)
                    .mergeHeroes(mergeHeroes)
                    .enhanceLimit(0)
                    .heroFilter(HeroFilter.FIVE_STAR)
                    .build());
        }

        System.out.println(String.format(Locale.ROOT, "导入完成：装备数量=%d，英雄数量=%d", itemDb.getAllItems().size(), heroDb.getAllHeroes().size()));
        if (heroDb.getAllHeroes().isEmpty()) {
            System.out.println("未导入英雄数据的原因：gears.txt 中的英雄对象仅包含基础字段，缺少前端在调用 /items/mergeHeroes 前追加的 data 字段。"
                    + "如果只调用 /items/mergeItems，则后端不会收到英雄信息，需要手动补全或单独调用英雄接口。");
        }
    }

    /**
     * 解析 gears.txt 或 gear.txt 文件，将 JSON 文本反序列化成 POJO。
     */
    private GearFilePayload readGearFile(final Path gearFilePath) throws IOException {
        try (Reader reader = Files.newBufferedReader(gearFilePath, StandardCharsets.UTF_8)) {
            return GSON.fromJson(reader, GearFilePayload.class);
        }
    }

    /**
     * gears.txt 原始结构。
     */
    private static class GearFilePayload {
        List<Item> items;
        List<RawHero> heroes;
    }

    /**
     * 截图导出的英雄只包含少量字段，需要结合 herodata.json 做二次补全。
     */
    private static class RawHero {
        Integer awaken;
        Integer stars;
        String name;
        String id;
    }

    /**
     * 将 herodata.json 的对象结构保存下来，便于生成 BaseStats 与 Hero。
     */
    private static class HeroDataEntry {
        Integer rarity;
        String attribute;
        String role;
        CalculatedStatus calculatedStatus;
        SkillGroup skills;

        BaseStats toBaseStats(final String name) {
            final HeroStats lv50 = calculatedStatus == null ? defaultHeroStats(name) : calculatedStatus.lv50FiveStarFullyAwakened.toHeroStats(name);
            final HeroStats lv60 = calculatedStatus == null ? defaultHeroStats(name) : calculatedStatus.lv60SixStarFullyAwakened.toHeroStats(name);
            final HeroSkills heroSkills = skills == null ? defaultHeroSkills() : skills.toHeroSkills();
            return BaseStats.builder()
                    .lv50FiveStarFullyAwakened(lv50)
                    .lv60SixStarFullyAwakened(lv60)
                    .skills(heroSkills)
                    .build();
        }

        Hero toHero(final RawHero rawHero) {
            final HeroSkills heroSkills = skills == null ? defaultHeroSkills() : skills.toHeroSkills();
            return Hero.builder()
                    .id(rawHero.id != null ? rawHero.id : UUID.randomUUID().toString())
                    .name(rawHero.name)
                    .stars(rawHero.stars == null ? 0 : rawHero.stars)
                    .rarity(rarity == null ? 0 : rarity)
                    .attribute(attribute)
                    .role(role)
                    .skills(heroSkills)
                    .equipment(new HashMap<>())
                    .builds(new ArrayList<>())
                    .build();
        }
    }

    /**
     * herodata.json 中的 calculatedStatus 节点。
     */
    private static class CalculatedStatus {
        StatusSnapshot lv50FiveStarFullyAwakened;
        StatusSnapshot lv60SixStarFullyAwakened;
    }

    /**
     * 每个星级的基础面板，字段与 HeroStats 一一对应。
     */
    private static class StatusSnapshot {
        Double atk;
        Double hp;
        Double def;
        Double spd;
        Double chc;
        Double chd;
        Double dac;
        Double eff;
        Double efr;
        Integer bonusMaxAtkPercent;
        Integer bonusMaxDefPercent;
        Integer bonusMaxHpPercent;
        Integer overrideAtk;
        Integer overrideHp;
        Integer overrideDef;
        Double overrideAdditionalCr;
        Double overrideAdditionalCd;
        Double overrideAdditionalSpd;
        Double overrideAdditionalEff;
        Double overrideAdditionalRes;

        HeroStats toHeroStats(final String name) {
            final BonusStats bonusStats = BonusStats.builder()
                    .bonusMaxAtkPercent(defaultInt(bonusMaxAtkPercent))
                    .bonusMaxDefPercent(defaultInt(bonusMaxDefPercent))
                    .bonusMaxHpPercent(defaultInt(bonusMaxHpPercent))
                    .overrideAtk(defaultInt(overrideAtk))
                    .overrideHp(defaultInt(overrideHp))
                    .overrideDef(defaultInt(overrideDef))
                    .overrideAdditionalCr((int) Math.round(defaultDouble(overrideAdditionalCr) * 100))
                    .overrideAdditionalCd((int) Math.round(defaultDouble(overrideAdditionalCd) * 100))
                    .overrideAdditionalSpd((int) Math.round(defaultDouble(overrideAdditionalSpd)))
                    .overrideAdditionalEff((int) Math.round(defaultDouble(overrideAdditionalEff) * 100))
                    .overrideAdditionalRes((int) Math.round(defaultDouble(overrideAdditionalRes) * 100))
                    .build();

            return HeroStats.builder()
                    .atk((int) Math.round(defaultDouble(atk)))
                    .hp((int) Math.round(defaultDouble(hp)))
                    .def((int) Math.round(defaultDouble(def)))
                    .spd((int) Math.round(defaultDouble(spd)))
                    .cr((int) Math.round(defaultDouble(chc) * 100))
                    .cd((int) Math.round(defaultDouble(chd) * 100))
                    .dac((int) Math.round(defaultDouble(dac) * 100))
                    .eff((int) Math.round(defaultDouble(eff) * 100))
                    .res((int) Math.round(defaultDouble(efr) * 100))
                    .bonusStats(bonusStats)
                    .name(name)
                    .build();
        }
    }

    /**
     * 技能信息，需要转换成后端的 SkillData 数组。
     */
    private static class SkillGroup {
        SkillDetail S1;
        SkillDetail S2;
        SkillDetail S3;

        HeroSkills toHeroSkills() {
            return HeroSkills.builder()
                    .S1(buildSkillArray(S1, "S1"))
                    .S2(buildSkillArray(S2, "S2"))
                    .S3(buildSkillArray(S3, "S3"))
                    .build();
        }
    }

    /**
     * 单个技能的详细数据。
     */
    private static class SkillDetail {
        String name;
        Float rate;
        Float pow;
        Integer targets;
        Float selfHpScaling;
        Float selfAtkScaling;
        Float selfDefScaling;
        Float selfSpdScaling;
        Float increasedValue;
        Float extraSelfHpScaling;
        Float extraSelfDefScaling;
        Float extraSelfAtkScaling;
        Float cdmgIncrease;
        Float penetration;
    }

    /**
     * gears.txt 中原生的英雄名称列表转换成后端可识别的 MergeHero 列表。
     */
    private List<MergeHero> convertHeroes(final List<RawHero> rawHeroes) {
        if (rawHeroes == null || rawHeroes.isEmpty()) {
            return ImmutableList.of();
        }

        final List<MergeHero> mergeHeroes = new ArrayList<>();
        for (final RawHero rawHero : rawHeroes) {
            final HeroDataEntry heroDataEntry = heroDataByName.get(rawHero.name);
            if (heroDataEntry == null) {
                System.out.println("跳过未知英雄：" + rawHero.name);
                continue;
            }

            final Hero hero = heroDataEntry.toHero(rawHero);
            mergeHeroes.add(new MergeHero(
                    rawHero.awaken == null ? 0 : rawHero.awaken,
                    rawHero.stars == null ? 0 : rawHero.stars,
                    rawHero.name,
                    rawHero.id,
                    hero
            ));
        }
        return mergeHeroes;
    }

    /**
     * gears.txt 中的装备缺少 augmentedStats/allowedMods，需要模拟 ItemAugmenter 的逻辑。
     */
    private void augmentItemStats(final Item item) {
        if (item == null) {
            return;
        }

        if (item.getId() == null) {
            item.setId(UUID.randomUUID().toString());
        }

        final AugmentedStats.AugmentedStatsBuilder statsBuilder = AugmentedStats.builder()
                .attack(0)
                .attackPercent(0)
                .critRate(0)
                .critDamage(0)
                .defense(0)
                .defensePercent(0)
                .effectResistance(0)
                .effectiveness(0)
                .health(0)
                .healthPercent(0)
                .speed(0);

        if (item.getMain() != null) {
            statsBuilder.mainType(item.getMain().getType());
            statsBuilder.mainValue(item.getMain().getValue() == null ? 0 : item.getMain().getValue());
        }

        if (item.getSubstats() != null) {
            for (final Stat sub : item.getSubstats()) {
                if (sub == null || sub.getType() == null || sub.getValue() == null) {
                    continue;
                }
                final int value = sub.getValue();
                switch (sub.getType()) {
                    case ATTACK:
                        statsBuilder.attack(value);
                        break;
                    case ATTACKPERCENT:
                        statsBuilder.attackPercent(value);
                        break;
                    case CRITRATE:
                        statsBuilder.critRate(value);
                        break;
                    case CRITDAMAGE:
                        statsBuilder.critDamage(value);
                        break;
                    case DEFENSE:
                        statsBuilder.defense(value);
                        break;
                    case DEFENSEPERCENT:
                        statsBuilder.defensePercent(value);
                        break;
                    case EFFECTRESISTANCE:
                        statsBuilder.effectResistance(value);
                        break;
                    case EFFECTIVENESS:
                        statsBuilder.effectiveness(value);
                        break;
                    case HEALTH:
                        statsBuilder.health(value);
                        break;
                    case HEALTHPERCENT:
                        statsBuilder.healthPercent(value);
                        break;
                    case SPEED:
                        statsBuilder.speed(value);
                        break;
                    default:
                        break;
                }
            }
        }

        final AugmentedStats stats = statsBuilder.build();
        item.setAugmentedStats(stats);
        item.setReforgedStats(stats);
        item.setUpgradeable(item.getEnhance() != null && item.getEnhance() < 15 ? 1 : 0);
        item.setReforgeable(0);
        item.setConvertable(0);
        item.setAllowedMods(buildAllowedMods(item));
    }

    /**
     * 生成 allowedMods 字符串，限制可出现的洗练属性。
     */
    private String buildAllowedMods(final Item item) {
        final List<String> allowed = new ArrayList<>(Arrays.asList(
                "Attack",
                "AttackPercent",
                "Defense",
                "DefensePercent",
                "Health",
                "HealthPercent",
                "Speed",
                "CriticalHitChancePercent",
                "CriticalHitDamagePercent",
                "EffectivenessPercent",
                "EffectResistancePercent"
        ));

        if (item.getMain() != null && item.getMain().getType() != null) {
            allowed.remove(statTypeToString(item.getMain().getType()));
        }
        if (item.getSubstats() != null) {
            for (final Stat sub : item.getSubstats()) {
                if (sub != null && sub.getType() != null) {
                    allowed.remove(statTypeToString(sub.getType()));
                }
            }
        }
        if (item.getGear() == Gear.WEAPON) {
            allowed.remove("Defense");
            allowed.remove("DefensePercent");
        }
        if (item.getGear() == Gear.ARMOR) {
            allowed.remove("Attack");
            allowed.remove("AttackPercent");
        }
        return "|" + allowed.stream().filter(Objects::nonNull).collect(Collectors.joining("|")) + "|";
    }

    /**
     * 将枚举映射回字符串，保持与前端 ItemAugmenter 一致。
     */
    private String statTypeToString(final StatType type) {
        switch (type) {
            case ATTACK:
                return "Attack";
            case ATTACKPERCENT:
                return "AttackPercent";
            case CRITRATE:
                return "CriticalHitChancePercent";
            case CRITDAMAGE:
                return "CriticalHitDamagePercent";
            case DEFENSE:
                return "Defense";
            case DEFENSEPERCENT:
                return "DefensePercent";
            case EFFECTRESISTANCE:
                return "EffectResistancePercent";
            case EFFECTIVENESS:
                return "EffectivenessPercent";
            case HEALTH:
                return "Health";
            case HEALTHPERCENT:
                return "HealthPercent";
            case SPEED:
                return "Speed";
            default:
                return null;
        }
    }

    /**
     * herodata.json 解析入口，将 JSON 转换成 HeroDataEntry 并写入 BaseStatsDb。
     */
    private void loadHeroBaseStats(final Path heroDataPath) throws IOException {
        try (Reader reader = Files.newBufferedReader(heroDataPath, StandardCharsets.UTF_8)) {
            final Type type = new TypeToken<Map<String, HeroDataEntry>>() { }.getType();
            heroDataByName = GSON.fromJson(reader, type);
        }

        final Map<String, BaseStats> baseStatsByName = new HashMap<>();
        for (final Map.Entry<String, HeroDataEntry> entry : heroDataByName.entrySet()) {
            baseStatsByName.put(entry.getKey(), entry.getValue().toBaseStats(entry.getKey()));
        }
        baseStatsDb.setBaseStatsByName(baseStatsByName);
    }

    /**
     * 处理缺失数据时返回默认的 HeroStats。
     */
    private static HeroStats defaultHeroStats(final String name) {
        return HeroStats.builder()
                .atk(0)
                .hp(0)
                .def(0)
                .spd(0)
                .cr(0)
                .cd(0)
                .dac(0)
                .eff(0)
                .res(0)
                .bonusStats(BonusStats.builder().build())
                .name(name)
                .build();
    }

    /**
     * 构造默认的技能占位数据，避免后续空指针。
     */
    private static HeroSkills defaultHeroSkills() {
        return HeroSkills.builder()
                .S1(buildSkillArray(null, "S1"))
                .S2(buildSkillArray(null, "S2"))
                .S3(buildSkillArray(null, "S3"))
                .build();
    }

    private static SkillData[] buildSkillArray(final SkillDetail detail, final String label) {
        final SkillData data = SkillData.builder()
                .name(detail != null && detail.name != null ? detail.name : label + " n/a")
                .rate(detail != null && detail.rate != null ? detail.rate : 0f)
                .pow(detail != null && detail.pow != null ? detail.pow : 0f)
                .targets(detail != null && detail.targets != null ? detail.targets : 0)
                .selfHpScaling(detail != null && detail.selfHpScaling != null ? detail.selfHpScaling : 0f)
                .selfAtkScaling(detail != null && detail.selfAtkScaling != null ? detail.selfAtkScaling : 0f)
                .selfDefScaling(detail != null && detail.selfDefScaling != null ? detail.selfDefScaling : 0f)
                .selfSpdScaling(detail != null && detail.selfSpdScaling != null ? detail.selfSpdScaling : 0f)
                .increasedValue(detail != null && detail.increasedValue != null ? detail.increasedValue : 0f)
                .extraSelfHpScaling(detail != null && detail.extraSelfHpScaling != null ? detail.extraSelfHpScaling : 0f)
                .extraSelfDefScaling(detail != null && detail.extraSelfDefScaling != null ? detail.extraSelfDefScaling : 0f)
                .extraSelfAtkScaling(detail != null && detail.extraSelfAtkScaling != null ? detail.extraSelfAtkScaling : 0f)
                .cdmgIncrease(detail != null && detail.cdmgIncrease != null ? detail.cdmgIncrease : 0f)
                .penetration(detail != null && detail.penetration != null ? detail.penetration : 0f)
                .build();
        return new SkillData[]{data};
    }

    /**
     * gears.txt 与 gear.txt 名称存在差异，测试脚本需要兼容两种命名。
     */
    private Path resolveGearFile() {
        final Path gears = Paths.get("gears.txt");
        if (Files.exists(gears)) {
            return gears;
        }
        final Path gear = Paths.get("gear.txt");
        if (Files.exists(gear)) {
            return gear;
        }
        return null;
    }

    private static int defaultInt(final Integer value) {
        return value == null ? 0 : value;
    }

    private static double defaultDouble(final Double value) {
        return value == null ? 0d : value;
    }
}
