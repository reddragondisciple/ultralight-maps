// Генерация стилей для офлайн-пака Protomaps (схема v4) и онлайн-подложки CyclOSM.
//
// - offline_hiking.json       — офлайн-пак, светлая тема (flavor light);
// - offline_hiking_dark.json  — офлайн-пак, ночная тема (flavor dark, красноватые акценты);
// - online_hiking.json        — растровая подложка CyclOSM + локальные слои (DEM, засветка,
//                               тропы/POI), для переключателя «Офлайн / CyclOSM».
//
// Общее: слои и шрифты/спрайты @protomaps/basemaps (flavor light/dark) + assets
// protomaps/basemaps-assets (OFL/MIT); имена шрифтов без пробелов (NotoSansRegular и т.п.);
// плейсхолдеры __PACK_URL__, __GLYPHS_URL__, __SPRITE_URL__, __DEM_URL__ подставляются
// приложением; поверх базовых слоёв — отмывка DEM, засветка, hiking_paths, hiking_pois.
// Онлайн-тайлы CyclOSM (a.tile-cyclosm.openstreetmap.fr) кэшируются ambient-кэшем MapLibre.
//
// Запуск: cd android/tools && npm install && node gen_basemap_style.mjs
// Шрифты и спрайты лежат в android/app/src/main/assets/{glyphs,sprites}.
import * as b from "@protomaps/basemaps";
import fs from "fs";
import path from "path";
import { fileURLToPath } from "url";

const here = path.dirname(fileURLToPath(import.meta.url));
const stylesDir = path.resolve(here, "../app/src/main/assets/styles");

function makeSources(online = false) {
  const sources = {
    protomaps: {
      type: "vector",
      url: "__PACK_URL__",
      attribution: "© OpenStreetMap contributors (ODbL)",
    },
    lightpollution_global: {
      type: "raster",
      tiles: ["asset://lightpollution/global/tiles/{z}/{x}/{y}.png"],
      tileSize: 256,
      minzoom: 0,
      maxzoom: 5,
      attribution: "Засветка: VIIRS VNL © EOG, Colorado School of Mines (CC-BY 4.0); глобальный слой 0,05°",
    },
    lightpollution: {
      type: "raster",
      tiles: ["asset://lightpollution/caucasus/tiles/{z}/{x}/{y}.png"],
      tileSize: 256,
      minzoom: 8,
      maxzoom: 10,
      attribution: "Засветка: VIIRS VNL © EOG, Colorado School of Mines (CC-BY 4.0); слой Кавказ 0,005°",
    },
    dem: {
      type: "raster-dem",
      tiles: ["__DEM_URL__"],
      tileSize: 256,
      minzoom: 9,
      maxzoom: 12,
      encoding: "terrarium",
    },
  };
  if (online) {
    sources.cyclosm = {
      type: "raster",
      tiles: ["https://a.tile-cyclosm.openstreetmap.fr/cyclosm/{z}/{x}/{y}.png"],
      tileSize: 256,
      minzoom: 0,
      maxzoom: 19,
      attribution: "© OpenStreetMap contributors · CyclOSM (cyclosm.org)",
    };
  }
  return sources;
}

const lightPollutionGlobal = {
  id: "light_pollution_global",
  type: "raster",
  source: "lightpollution_global",
  minzoom: 0,
  paint: { "raster-opacity": 0.30, "raster-fade-duration": 0 },
};
const lightPollution = {
  id: "light_pollution",
  type: "raster",
  source: "lightpollution",
  minzoom: 8,
  paint: { "raster-opacity": 0.20, "raster-fade-duration": 0 },
};

function buildOverlays(dark) {
  const hillshade = {
    id: "hillshade",
    type: "hillshade",
    source: "dem",
    paint: dark
      ? {
          "hillshade-exaggeration": 0.45,
          "hillshade-shadow-color": "#000000",
          "hillshade-highlight-color": "#7a6650",
          "hillshade-accent-color": "#1c130c",
        }
      : {
          "hillshade-exaggeration": 0.4,
          "hillshade-shadow-color": "#4a4238",
          "hillshade-highlight-color": "#ffffff",
          "hillshade-accent-color": "#3a342c",
        },
  };
  const hikingPaths = {
    id: "hiking_paths",
    type: "line",
    source: "protomaps",
    "source-layer": "roads",
    minzoom: 11,
    // Легаси-синтаксис фильтров: MapLibre Native не принимает здесь выражения ["get", ...].
    filter: ["all", ["!has", "is_tunnel"], ["!has", "is_bridge"], ["==", "kind", "path"]],
    paint: {
      "line-color": dark ? "#FF8A4C" : "#9a3412",
      "line-width": ["interpolate", ["linear"], ["zoom"], 11, 0.8, 14, 1.7, 16, 2.6],
      "line-dasharray": [1.8, 1.1],
      "line-opacity": 0.9,
    },
  };
  const hikingPois = {
    id: "hiking_pois",
    type: "symbol",
    source: "protomaps",
    "source-layer": "pois",
    minzoom: 11,
    filter: [
      "in", "kind", "peak", "saddle", "alpine_hut", "wilderness_hut", "shelter",
      "viewpoint", "campsite", "spring", "drinking_water",
    ],
    layout: {
      "text-field": ["coalesce", ["get", "name:ru"], ["get", "name"]],
      "text-font": ["NotoSansMedium"],
      "text-size": ["interpolate", ["linear"], ["zoom"], 11, 10, 15, 13, 17, 15],
      "text-max-width": 9,
      "text-anchor": "top",
      "text-offset": [0, 0.4],
      "text-padding": 2,
    },
    paint: {
      "text-color": dark ? "#F0C090" : "#4a2f14",
      "text-halo-color": dark ? "rgba(0,0,0,0.85)" : "rgba(255,255,255,0.85)",
      "text-halo-width": 1.2,
    },
  };
  return { hillshade, hikingPaths, hikingPois };
}

function buildOfflineStyle(flavorName, dark) {
  const flavor = b.namedFlavor(flavorName);
  const layers = b.layers("protomaps", flavor, { lang: "ru" });
  const { hillshade, hikingPaths, hikingPois } = buildOverlays(dark);

  const waterIdx = layers.findIndex((l) => l.id === "water");
  layers.splice(waterIdx >= 0 ? waterIdx : layers.length, 0, hillshade);

  const roadsIdx = layers.findIndex((l) => l.id === "roads_tunnels_other_casing" || l.id === "roads_other");
  if (roadsIdx >= 0) layers.splice(roadsIdx, 0, lightPollutionGlobal, lightPollution);
  else layers.push(lightPollutionGlobal, lightPollution);

  const roadsOther = layers.findIndex((l) => l.id === "roads_other");
  layers.splice(roadsOther >= 0 ? roadsOther + 1 : layers.length, 0, hikingPaths);
  layers.push(hikingPois);

  return {
    version: 8,
    name: dark ? "Ultralight Hiking Offline Dark" : "Ultralight Hiking Offline",
    glyphs: "__GLYPHS_URL__",
    sprite: "__SPRITE_URL__",
    sources: makeSources(false),
    layers,
  };
}

function buildOnlineStyle() {
  const { hillshade, hikingPaths, hikingPois } = buildOverlays(false);
  const layers = [
    { id: "background", type: "background", paint: { "background-color": "#E9ECE2" } },
    {
      id: "online_basemap",
      type: "raster",
      source: "cyclosm",
      paint: { "raster-opacity": 1, "raster-fade-duration": 120 },
    },
    hillshade,
    lightPollutionGlobal,
    lightPollution,
    hikingPaths,
    hikingPois,
  ];
  return {
    version: 8,
    name: "Ultralight Hiking Online (CyclOSM)",
    glyphs: "__GLYPHS_URL__",
    sprite: "__SPRITE_URL__",
    sources: makeSources(true),
    layers,
  };
}

function normalizeFonts(obj) {
  let text = JSON.stringify(obj, null, 1);
  for (const [from, to] of [
    ["Noto Sans Regular", "NotoSansRegular"],
    ["Noto Sans Medium", "NotoSansMedium"],
    ["Noto Sans Italic", "NotoSansItalic"],
  ]) {
    text = text.split(`"${from}"`).join(`"${to}"`);
  }
  return text;
}

function writeStyle(fileName, style, label) {
  const outPath = path.join(stylesDir, fileName);
  fs.writeFileSync(outPath, normalizeFonts(style));
  console.log(`Wrote ${outPath}: ${label}, ${style.layers.length} layers, ${fs.statSync(outPath).size} bytes`);
}

writeStyle("offline_hiking.json", buildOfflineStyle("light", false), "offline light");
writeStyle("offline_hiking_dark.json", buildOfflineStyle("dark", true), "offline dark");
writeStyle("online_hiking.json", buildOnlineStyle(), "online CyclOSM");
