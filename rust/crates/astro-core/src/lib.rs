//! Астрономия для планировщика: Солнце, Луна, центр Млечного Пути, события суток.
//!
//! Точность рассчитана на планирование съёмки: Солнце ~0,01°, Луна ~несколько угловых
//! минут (упрощённая теория Шлютера с основными возмущениями), события — секунды-минуты.
//! Все углы в градусах; азимут отсчитывается от севера по часовой стрелке.

use std::f64::consts::PI;
use std::sync::OnceLock;

const DEG: f64 = PI / 180.0;

fn norm360(x: f64) -> f64 {
    x.rem_euclid(360.0)
}

fn sind(x: f64) -> f64 {
    x.to_radians().sin()
}

fn cosd(x: f64) -> f64 {
    x.to_radians().cos()
}

fn asind(x: f64) -> f64 {
    x.clamp(-1.0, 1.0).asin().to_degrees()
}

fn atan2d(y: f64, x: f64) -> f64 {
    y.atan2(x).to_degrees()
}

/// Юлианская дата из Unix-времени (UTC, секунды).
pub fn julian_day(unix_seconds: f64) -> f64 {
    unix_seconds / 86400.0 + 2440587.5
}

/// Unix-время (UTC, секунды) из юлианской даты.
pub fn unix_from_julian_day(jd: f64) -> f64 {
    (jd - 2440587.5) * 86400.0
}

/// Гринвичское среднее звёздное время, градусы.
pub fn gmst_deg(jd: f64) -> f64 {
    let d = jd - 2451545.0;
    let t = d / 36525.0;
    norm360(280.46061837 + 360.98564736629 * d + 0.000387933 * t * t - t * t * t / 38_710_000.0)
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Equatorial {
    /// Прямое восхождение, градусы [0, 360).
    pub ra_deg: f64,
    /// Склонение, градусы.
    pub dec_deg: f64,
}

/// Экваториальные координаты -> горизонтальные (высота, азимут от севера по часовой).
pub fn equatorial_to_horizontal(eq: Equatorial, lat_deg: f64, lon_deg: f64, jd: f64) -> (f64, f64) {
    let lst = norm360(gmst_deg(jd) + lon_deg);
    let hour_angle = (lst - eq.ra_deg).to_radians();
    let lat = lat_deg.to_radians();
    let dec = eq.dec_deg.to_radians();
    let sin_alt = lat.sin() * dec.sin() + lat.cos() * dec.cos() * hour_angle.cos();
    let alt = asind(sin_alt);
    let y = lat.cos() * dec.sin() - lat.sin() * dec.cos() * hour_angle.cos();
    let x = -dec.cos() * hour_angle.sin();
    let az = norm360(atan2d(x, y));
    (alt, az)
}

// ---------------------------------------------------------------------------
// Солнце (низкоточные формулы Meeus)
// ---------------------------------------------------------------------------

/// Геометрическая эклиптическая долгота Солнца, градусы.
pub fn sun_ecliptic_longitude(jd: f64) -> f64 {
    let n = jd - 2451545.0;
    let mean_lon = norm360(280.460 + 0.9856474 * n);
    let mean_anom = norm360(357.528 + 0.9856003 * n);
    norm360(mean_lon + 1.915 * sind(mean_anom) + 0.020 * sind(2.0 * mean_anom))
}

pub fn obliquity_deg(jd: f64) -> f64 {
    23.439 - 0.0000004 * (jd - 2451545.0)
}

pub fn sun_equatorial(jd: f64) -> Equatorial {
    let lambda = sun_ecliptic_longitude(jd);
    let eps = obliquity_deg(jd);
    let ra = norm360(atan2d(cosd(eps) * sind(lambda), cosd(lambda)));
    let dec = asind(sind(eps) * sind(lambda));
    Equatorial {
        ra_deg: ra,
        dec_deg: dec,
    }
}

pub fn sun_horizontal(jd: f64, lat_deg: f64, lon_deg: f64) -> (f64, f64) {
    equatorial_to_horizontal(sun_equatorial(jd), lat_deg, lon_deg, jd)
}

// ---------------------------------------------------------------------------
// Луна (упрощённая теория Шлютера + основные возмущения)
// ---------------------------------------------------------------------------

/// Геоцентрические эклиптические координаты Луны и расстояние в радиусах Земли.
pub fn moon_ecliptic(jd: f64) -> (f64, f64, f64) {
    let d = jd - 2451543.5; // от 1999-12-31 0h UT (эпоха элементов Шлютера)
    let n = norm360(125.1228 - 0.0529538083 * d);
    let i = 5.1454;
    let w = norm360(318.0634 + 0.1643573223 * d);
    let a = 60.2666;
    let e = 0.0549;
    let m_deg = norm360(115.3654 + 13.0649929509 * d);

    // Решение уравнения Кеплера в радианах.
    let m = m_deg * DEG;
    let mut ecc = m + e * m.sin();
    for _ in 0..8 {
        ecc -= (ecc - e * ecc.sin() - m) / (1.0 - e * ecc.cos());
    }
    let x = a * (ecc.cos() - e);
    let y = a * (1.0 - e * e).sqrt() * ecc.sin();
    let r = (x * x + y * y).sqrt();
    let v = y.atan2(x).to_degrees();
    let u = (v + w).to_radians();
    let n_r = n * DEG;
    let i_r = i * DEG;
    let x_ecl = r * (n_r.cos() * u.cos() - n_r.sin() * u.sin() * i_r.cos());
    let y_ecl = r * (n_r.sin() * u.cos() + n_r.cos() * u.sin() * i_r.cos());
    let z_ecl = r * (u.sin() * i_r.sin());
    let mut lon = norm360(atan2d(y_ecl, x_ecl));
    let mut lat = atan2d(z_ecl, (x_ecl * x_ecl + y_ecl * y_ecl).sqrt());

    // Возмущения от Солнца и формы орбиты.
    let m_sun = norm360(356.0470 + 0.9856002585 * d);
    let w_sun = norm360(282.9404 + 4.70935e-5 * d);
    let l_sun = norm360(m_sun + w_sun);
    let l_moon = norm360(n + w + m_deg);
    let d_elong = norm360(l_moon - l_sun);
    let f = norm360(l_moon - n);

    lon += -1.274 * sind(m_deg - 2.0 * d_elong) + 0.658 * sind(2.0 * d_elong)
        - 0.186 * sind(m_sun)
        - 0.059 * sind(2.0 * m_deg - 2.0 * d_elong)
        - 0.057 * sind(m_deg - 2.0 * d_elong + m_sun)
        + 0.053 * sind(m_deg + 2.0 * d_elong)
        + 0.046 * sind(2.0 * d_elong - m_sun)
        + 0.041 * sind(m_deg - m_sun)
        - 0.035 * sind(d_elong)
        - 0.031 * sind(m_deg + m_sun)
        - 0.015 * sind(2.0 * f - 2.0 * d_elong)
        + 0.011 * sind(m_deg - 4.0 * d_elong);
    lat += -0.173 * sind(f - 2.0 * d_elong)
        - 0.055 * sind(m_deg - f - 2.0 * d_elong)
        - 0.046 * sind(m_deg + f - 2.0 * d_elong)
        + 0.033 * sind(f + 2.0 * d_elong)
        + 0.017 * sind(2.0 * m_deg + f);

    (norm360(lon), lat, r)
}

pub fn moon_equatorial(jd: f64) -> (Equatorial, f64) {
    let (lon, lat, r) = moon_ecliptic(jd);
    let eps = obliquity_deg(jd);
    let (sl, cl) = (sind(lat), cosd(lat));
    // Стандартное преобразование эклиптика -> экватор.
    let x_eq = cl * cosd(lon);
    let y_eq = cl * sind(lon) * cosd(eps) - sl * sind(eps);
    let z_eq = cl * sind(lon) * sind(eps) + sl * cosd(eps);
    let ra = norm360(atan2d(y_eq, x_eq));
    let dec = asind(z_eq);
    (
        Equatorial {
            ra_deg: ra,
            dec_deg: dec,
        },
        r,
    )
}

/// Топоцентрическая высота Луны (с поправкой на параллакс), азимут и горизонтальный
/// параллакс в градусах.
pub fn moon_horizontal(jd: f64, lat_deg: f64, lon_deg: f64) -> (f64, f64, f64) {
    let (eq, r) = moon_equatorial(jd);
    let (alt_geo, az) = equatorial_to_horizontal(eq, lat_deg, lon_deg, jd);
    let parallax = asind(1.0 / r);
    let alt = alt_geo - asind(sind(parallax) * cosd(alt_geo));
    (alt, az, parallax)
}

/// Доля освещённого диска Луны [0, 1].
pub fn moon_illumination_fraction(jd: f64) -> f64 {
    let (lon_m, lat_m, _) = moon_ecliptic(jd);
    let lon_s = sun_ecliptic_longitude(jd);
    let cos_elong = cosd(lat_m) * cosd(lon_m - lon_s);
    (1.0 - cos_elong) / 2.0
}

// ---------------------------------------------------------------------------
// Млечный Путь (центр Галактики, J2000)
// ---------------------------------------------------------------------------

pub fn milky_way_equatorial() -> Equatorial {
    Equatorial {
        ra_deg: 266.4168,
        dec_deg: -29.0078,
    }
}

pub fn milky_way_horizontal(jd: f64, lat_deg: f64, lon_deg: f64) -> (f64, f64) {
    equatorial_to_horizontal(milky_way_equatorial(), lat_deg, lon_deg, jd)
}

/// Шаг сетки по галактической долготе для линии Млечного Пути (градусы): 0, 5, ..., 360.
pub const MILKY_WAY_BAND_STEP_DEG: f64 = 5.0;

/// Точка линии галактического экватора (Млечного Пути) в горизонтальных координатах.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct MilkyWayBandPoint {
    pub azimuth_deg: f64,
    pub altitude_deg: f64,
}

/// Точки центральной линии галактического экватора (b = 0) для галактических долгот
/// 0, 5, ..., 360° (73 точки) в горизонтальных координатах на момент jd.
/// Матрица перехода J2000 галактические -> экваториальные (Hipparcos, транспонированная).
pub fn milky_way_band_points(jd: f64, lat_deg: f64, lon_deg: f64) -> Vec<MilkyWayBandPoint> {
    // Столбцы стандартной матрицы galactic->equatorial (в коде — через transpose).
    const M: [[f64; 3]; 3] = [
        [-0.0548755604, -0.8734370902, -0.4838350155],
        [0.4941094279, -0.4448296300, 0.7469822445],
        [-0.8676661490, -0.1980763734, 0.4559837762],
    ];
    let steps = (360.0 / MILKY_WAY_BAND_STEP_DEG).round() as usize;
    (0..=steps)
        .map(|i| {
            let l = (i as f64 * MILKY_WAY_BAND_STEP_DEG).to_radians();
            let (gx, gy) = (l.cos(), l.sin());
            // eq = M^T * gal
            let xe = M[0][0] * gx + M[1][0] * gy;
            let ye = M[0][1] * gx + M[1][1] * gy;
            let ze = M[0][2] * gx + M[1][2] * gy;
            let eq = Equatorial {
                ra_deg: norm360(atan2d(ye, xe)),
                dec_deg: asind(ze),
            };
            let (alt, az) = equatorial_to_horizontal(eq, lat_deg, lon_deg, jd);
            MilkyWayBandPoint {
                azimuth_deg: az,
                altitude_deg: alt,
            }
        })
        .collect()
}

// ---------------------------------------------------------------------------
// Каталог объектов глубокого космоса (подмножество OpenNGC: Мессье + яркие NGC/IC)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
pub struct Dso {
    pub id: String,
    pub kind: String,
    pub ra_deg: f64,
    pub dec_deg: f64,
    pub mag: f64,
    pub common_name: String,
    /// Сокращение созвездия по IAU (And, Ori, Tau, ...).
    pub constellation: String,
}

static DSO_CATALOG: OnceLock<Vec<Dso>> = OnceLock::new();

/// Встроенный каталог DSO (391 объект: 108 объектов Мессье + яркие NGC/IC до 9ᵐ).
/// Данные: OpenNGC (CC BY-SA 4.0), https://github.com/mattiaverga/OpenNGC.
pub fn dso_catalog() -> &'static [Dso] {
    DSO_CATALOG.get_or_init(|| {
        include_str!("dso_catalog.csv")
            .lines()
            .skip(1)
            .filter_map(|line| {
                let mut parts = line.split(';');
                let id = parts.next()?.trim();
                let kind = parts.next()?.trim();
                let ra_deg = parts.next()?.trim().parse::<f64>().ok()?;
                let dec_deg = parts.next()?.trim().parse::<f64>().ok()?;
                let mag = parts.next()?.trim().parse::<f64>().ok()?;
                let common_name = parts.next().unwrap_or("").trim().to_string();
                let constellation = parts.next().unwrap_or("").trim().to_string();
                if id.is_empty() {
                    return None;
                }
                Some(Dso {
                    id: id.to_string(),
                    kind: kind.to_string(),
                    ra_deg,
                    dec_deg,
                    mag,
                    common_name,
                    constellation,
                })
            })
            .collect()
    })
}

/// Русские названия созвездий по сокращениям IAU (88 созвездий).
pub fn constellation_ru(abbr: &str) -> &'static str {
    match abbr {
        "And" => "Андромеда",
        "Ant" => "Насос",
        "Aps" => "Райская Птица",
        "Aqr" => "Водолей",
        "Aql" => "Орёл",
        "Ara" => "Жертвенник",
        "Ari" => "Овен",
        "Aur" => "Возничий",
        "Boo" => "Волопас",
        "Cae" => "Резец",
        "Cam" => "Жираф",
        "Cnc" => "Рак",
        "CVn" => "Гончие Псы",
        "CMa" => "Большой Пёс",
        "CMi" => "Малый Пёс",
        "Cap" => "Козерог",
        "Car" => "Киль",
        "Cas" => "Кассиопея",
        "Cen" => "Центавр",
        "Cep" => "Цефей",
        "Cet" => "Кит",
        "Cha" => "Хамелеон",
        "Cir" => "Циркуль",
        "Col" => "Голубь",
        "Com" => "Волосы Вероники",
        "CrA" => "Южная Корона",
        "CrB" => "Северная Корона",
        "Crv" => "Ворон",
        "Crt" => "Чаша",
        "Cru" => "Южный Крест",
        "Cyg" => "Лебедь",
        "Del" => "Дельфин",
        "Dor" => "Золотая Рыба",
        "Dra" => "Дракон",
        "Equ" => "Малый Конь",
        "Eri" => "Эридан",
        "For" => "Печь",
        "Gem" => "Близнецы",
        "Gru" => "Журавль",
        "Her" => "Геркулес",
        "Hor" => "Часы",
        "Hya" => "Гидра",
        "Hyi" => "Южная Гидра",
        "Ind" => "Индеец",
        "Lac" => "Ящерица",
        "Leo" => "Лев",
        "LMi" => "Малый Лев",
        "Lep" => "Заяц",
        "Lib" => "Весы",
        "Lup" => "Волк",
        "Lyn" => "Рысь",
        "Lyr" => "Лира",
        "Men" => "Столовая Гора",
        "Mic" => "Микроскоп",
        "Mon" => "Единорог",
        "Mus" => "Муха",
        "Nor" => "Наугольник",
        "Oct" => "Октант",
        "Oph" => "Змееносец",
        "Ori" => "Орион",
        "Pav" => "Павлин",
        "Peg" => "Пегас",
        "Per" => "Персей",
        "Phe" => "Феникс",
        "Pic" => "Живописец",
        "Psc" => "Рыбы",
        "PsA" => "Южная Рыба",
        "Pup" => "Корма",
        "Pyx" => "Компас",
        "Ret" => "Сетка",
        "Sge" => "Стрела",
        "Sgr" => "Стрелец",
        "Sco" => "Скорпион",
        "Scl" => "Скульптор",
        "Sct" => "Щит",
        "Ser" | "Se1" | "Se2" => "Змея",
        "Sex" => "Секстант",
        "Tau" => "Телец",
        "Tel" => "Телескоп",
        "Tri" => "Треугольник",
        "TrA" => "Южный Треугольник",
        "Tuc" => "Тукан",
        "UMa" => "Большая Медведица",
        "UMi" => "Малая Медведица",
        "Vel" => "Паруса",
        "Vir" => "Дева",
        "Vol" => "Летучая Рыба",
        "Vul" => "Лисичка",
        _ => "",
    }
}

#[derive(Debug, Clone, Copy)]
pub struct DsoPosition {
    pub index: usize,
    pub altitude_deg: f64,
    pub azimuth_deg: f64,
}

/// Горизонтальные координаты всех объектов каталога на момент jd.
pub fn dso_positions(jd: f64, lat_deg: f64, lon_deg: f64) -> Vec<DsoPosition> {
    dso_catalog()
        .iter()
        .enumerate()
        .map(|(index, dso)| {
            let (alt, az) = equatorial_to_horizontal(
                Equatorial {
                    ra_deg: dso.ra_deg,
                    dec_deg: dso.dec_deg,
                },
                lat_deg,
                lon_deg,
                jd,
            );
            DsoPosition {
                index,
                altitude_deg: alt,
                azimuth_deg: az,
            }
        })
        .collect()
}

// ---------------------------------------------------------------------------
// Минимальные созвездия и ярчайшие звёзды (для профиля горизонта)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
pub struct ConstellationSegment {
    pub constellation: String,
    pub a: Equatorial,
    pub b: Equatorial,
}

#[derive(Debug, Clone)]
pub struct BrightStar {
    pub constellation: String,
    pub name: String,
    pub eq: Equatorial,
    pub mag: f64,
}

static CONSTELLATION_LINES: OnceLock<Vec<ConstellationSegment>> = OnceLock::new();
static BRIGHTEST_STARS: OnceLock<Vec<BrightStar>> = OnceLock::new();

/// Минимальные фигуры созвездий (743 отрезка): линии из d3-celestial (BSD-3-Clause),
/// координаты [RA, Dec] в градусах.
pub fn constellation_lines() -> &'static [ConstellationSegment] {
    CONSTELLATION_LINES.get_or_init(|| {
        include_str!("constellation_lines.csv")
            .lines()
            .skip(1)
            .filter_map(|line| {
                let mut p = line.split(';');
                let con = p.next()?.trim();
                let ra1: f64 = p.next()?.trim().parse().ok()?;
                let dec1: f64 = p.next()?.trim().parse().ok()?;
                let ra2: f64 = p.next()?.trim().parse().ok()?;
                let dec2: f64 = p.next()?.trim().parse().ok()?;
                if con.is_empty() {
                    return None;
                }
                Some(ConstellationSegment {
                    constellation: con.to_string(),
                    a: Equatorial {
                        ra_deg: ra1.rem_euclid(360.0),
                        dec_deg: dec1,
                    },
                    b: Equatorial {
                        ra_deg: ra2.rem_euclid(360.0),
                        dec_deg: dec2,
                    },
                })
            })
            .collect()
    })
}

/// Ярчайшая звезда каждого из 88 созвездий (по каталогу HYG, CC BY-SA 4.0).
pub fn brightest_stars() -> &'static [BrightStar] {
    BRIGHTEST_STARS.get_or_init(|| {
        include_str!("brightest_stars.csv")
            .lines()
            .skip(1)
            .filter_map(|line| {
                let mut p = line.split(';');
                let con = p.next()?.trim();
                let name = p.next()?.trim();
                let ra: f64 = p.next()?.trim().parse().ok()?;
                let dec: f64 = p.next()?.trim().parse().ok()?;
                let mag: f64 = p.next()?.trim().parse().ok()?;
                if con.is_empty() {
                    return None;
                }
                Some(BrightStar {
                    constellation: con.to_string(),
                    name: name.to_string(),
                    eq: Equatorial {
                        ra_deg: ra.rem_euclid(360.0),
                        dec_deg: dec,
                    },
                    mag,
                })
            })
            .collect()
    })
}

// ---------------------------------------------------------------------------
// Планеты (приближённые элементы орбит JPL, 1800–2050)
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
pub struct PlanetPosition {
    pub id: &'static str,
    pub name_ru: &'static str,
    pub symbol: &'static str,
    pub altitude_deg: f64,
    pub azimuth_deg: f64,
}

struct OrbitElements {
    a: f64,
    a_rate: f64,
    e: f64,
    e_rate: f64,
    inc: f64,
    inc_rate: f64,
    l: f64,
    l_rate: f64,
    lp: f64,
    lp_rate: f64,
    node: f64,
    node_rate: f64,
}

const PLANETS: [(&str, &str, &str, OrbitElements); 7] = [
    (
        "mercury",
        "Меркурий",
        "☿",
        OrbitElements {
            a: 0.38709927,
            a_rate: 0.00000037,
            e: 0.20563593,
            e_rate: 0.00001906,
            inc: 7.00497902,
            inc_rate: -0.00594749,
            l: 252.25032350,
            l_rate: 149472.67411175,
            lp: 77.45779628,
            lp_rate: 0.16047689,
            node: 48.33076593,
            node_rate: -0.12534081,
        },
    ),
    (
        "venus",
        "Венера",
        "♀",
        OrbitElements {
            a: 0.72333566,
            a_rate: 0.00000390,
            e: 0.00677672,
            e_rate: -0.00004107,
            inc: 3.39467605,
            inc_rate: -0.00078890,
            l: 181.97909950,
            l_rate: 58517.81538729,
            lp: 131.60246718,
            lp_rate: 0.00268329,
            node: 76.67984255,
            node_rate: -0.27769418,
        },
    ),
    (
        "mars",
        "Марс",
        "♂",
        OrbitElements {
            a: 1.52371034,
            a_rate: 0.00001847,
            e: 0.09339410,
            e_rate: 0.00007882,
            inc: 1.84969142,
            inc_rate: -0.00813131,
            l: -4.55343205,
            l_rate: 19140.30268499,
            lp: -23.94362959,
            lp_rate: 0.44441088,
            node: 49.55953891,
            node_rate: -0.29257343,
        },
    ),
    (
        "jupiter",
        "Юпитер",
        "♃",
        OrbitElements {
            a: 5.20288700,
            a_rate: -0.00011607,
            e: 0.04838624,
            e_rate: -0.00013253,
            inc: 1.30439695,
            inc_rate: -0.00183714,
            l: 34.39644051,
            l_rate: 3034.74612775,
            lp: 14.72847983,
            lp_rate: 0.21252668,
            node: 100.47390909,
            node_rate: 0.20469106,
        },
    ),
    (
        "saturn",
        "Сатурн",
        "♄",
        OrbitElements {
            a: 9.53667594,
            a_rate: -0.00125060,
            e: 0.05386179,
            e_rate: -0.00050991,
            inc: 2.48599187,
            inc_rate: 0.00193609,
            l: 49.95424423,
            l_rate: 1222.49362201,
            lp: 92.59887831,
            lp_rate: -0.41897216,
            node: 113.66242448,
            node_rate: -0.28867794,
        },
    ),
    (
        "uranus",
        "Уран",
        "♅",
        OrbitElements {
            a: 19.18916464,
            a_rate: -0.00196176,
            e: 0.04725744,
            e_rate: -0.00004397,
            inc: 0.77263783,
            inc_rate: -0.00242939,
            l: 313.23810451,
            l_rate: 428.48202785,
            lp: 170.95427630,
            lp_rate: 0.40805281,
            node: 74.01692503,
            node_rate: 0.04240589,
        },
    ),
    (
        "neptune",
        "Нептун",
        "♆",
        OrbitElements {
            a: 30.06992276,
            a_rate: 0.00026291,
            e: 0.00859048,
            e_rate: 0.00005105,
            inc: 1.77004347,
            inc_rate: 0.00035372,
            l: -55.12002969,
            l_rate: 218.45945325,
            lp: 44.96476227,
            lp_rate: -0.32241464,
            node: 131.78422574,
            node_rate: -0.00508664,
        },
    ),
];

const EARTH_ELEMENTS: OrbitElements = OrbitElements {
    a: 1.00000261,
    a_rate: 0.00000562,
    e: 0.01671123,
    e_rate: -0.00004392,
    inc: -0.00001531,
    inc_rate: -0.01294668,
    l: 100.46457166,
    l_rate: 35999.37244981,
    lp: 102.93768193,
    lp_rate: 0.32327364,
    node: 0.0,
    node_rate: 0.0,
};

fn kepler_anomaly(mean_anomaly_rad: f64, e: f64) -> f64 {
    let mut ecc = mean_anomaly_rad + e * mean_anomaly_rad.sin();
    for _ in 0..12 {
        let delta = (ecc - e * ecc.sin() - mean_anomaly_rad) / (1.0 - e * ecc.cos());
        ecc -= delta;
        if delta.abs() < 1e-12 {
            break;
        }
    }
    ecc
}

fn heliocentric_ecliptic(el: &OrbitElements, t_centuries: f64) -> [f64; 3] {
    let a = el.a + el.a_rate * t_centuries;
    let e = el.e + el.e_rate * t_centuries;
    let inc = (el.inc + el.inc_rate * t_centuries).to_radians();
    let l = el.l + el.l_rate * t_centuries;
    let lp = el.lp + el.lp_rate * t_centuries;
    let node = (el.node + el.node_rate * t_centuries).to_radians();
    let m = norm360(l - lp).to_radians();
    let ecc = kepler_anomaly(m, e);
    let xp = a * (ecc.cos() - e);
    let yp = a * (1.0 - e * e).sqrt() * ecc.sin();
    let omega = (lp - el.node - el.node_rate * t_centuries).to_radians();
    let (co, so) = (omega.cos(), omega.sin());
    let (cn, sn) = (node.cos(), node.sin());
    let (ci, si) = (inc.cos(), inc.sin());
    [
        (cn * co - sn * so * ci) * xp + (-cn * so - sn * co * ci) * yp,
        (sn * co + cn * so * ci) * xp + (-sn * so + cn * co * ci) * yp,
        (so * si) * xp + (co * si) * yp,
    ]
}

/// Геоцентрические экваториальные координаты планеты (J2000) на момент jd.
pub fn planet_equatorial(jd: f64, index: usize) -> Equatorial {
    let t = (jd - 2451545.0) / 36525.0;
    let p = heliocentric_ecliptic(&PLANETS[index].3, t);
    let e = heliocentric_ecliptic(&EARTH_ELEMENTS, t);
    let (xg, yg, zg) = (p[0] - e[0], p[1] - e[1], p[2] - e[2]);
    let eps = obliquity_deg(jd).to_radians();
    let xe = xg;
    let ye = yg * eps.cos() - zg * eps.sin();
    let ze = yg * eps.sin() + zg * eps.cos();
    let r = (xe * xe + ye * ye + ze * ze).sqrt();
    Equatorial {
        ra_deg: norm360(atan2d(ye, xe)),
        dec_deg: asind(ze / r),
    }
}

/// Прецессия экваториальных координат от J2000 к дате (простая формула IAU).
fn precess_j2000_to_date(eq: Equatorial, jd: f64) -> Equatorial {
    let t = (jd - 2451545.0) / 36525.0;
    let arcsec = |x: f64| x / 3600.0 * DEG;
    let zeta = arcsec(2306.2181 * t + 0.30188 * t * t + 0.017998 * t * t * t);
    let z = arcsec(2306.2181 * t + 1.09468 * t * t + 0.018203 * t * t * t);
    let theta = arcsec(2004.3109 * t - 0.42665 * t * t - 0.041833 * t * t * t);
    let ra = eq.ra_deg * DEG + zeta;
    let dec = eq.dec_deg * DEG;
    let a = dec.cos() * ra.sin();
    let b = theta.cos() * dec.cos() * ra.cos() - theta.sin() * dec.sin();
    let c = theta.sin() * dec.cos() * ra.cos() + theta.cos() * dec.sin();
    Equatorial {
        ra_deg: norm360(atan2d(a, b) + z.to_degrees()),
        dec_deg: asind(c),
    }
}

/// Горизонтальные координаты семи планет (от Меркурия до Нептуна) на момент jd.
pub fn planet_positions(jd: f64, lat_deg: f64, lon_deg: f64) -> Vec<PlanetPosition> {
    PLANETS
        .iter()
        .enumerate()
        .map(|(i, (id, name_ru, symbol, _))| {
            let eq = precess_j2000_to_date(planet_equatorial(jd, i), jd);
            let (alt, az) = equatorial_to_horizontal(eq, lat_deg, lon_deg, jd);
            PlanetPosition {
                id,
                name_ru,
                symbol,
                altitude_deg: alt,
                azimuth_deg: az,
            }
        })
        .collect()
}

// ---------------------------------------------------------------------------
// Состояние неба и события
// ---------------------------------------------------------------------------

#[derive(Debug, Clone)]
pub struct SkyState {
    pub sun_altitude_deg: f64,
    pub sun_azimuth_deg: f64,
    pub moon_altitude_deg: f64,
    pub moon_azimuth_deg: f64,
    pub moon_illumination: f64,
    pub milky_way_altitude_deg: f64,
    pub milky_way_azimuth_deg: f64,
    /// Точки линии галактического экватора (Млечного Пути) в горизонтальных координатах.
    pub milky_way_band: Vec<MilkyWayBandPoint>,
}

pub fn sky_state(unix_time: f64, lat_deg: f64, lon_deg: f64) -> SkyState {
    let jd = julian_day(unix_time);
    let (sun_alt, sun_az) = sun_horizontal(jd, lat_deg, lon_deg);
    let (moon_alt, moon_az, _) = moon_horizontal(jd, lat_deg, lon_deg);
    let (mw_alt, mw_az) = milky_way_horizontal(jd, lat_deg, lon_deg);
    SkyState {
        sun_altitude_deg: sun_alt,
        sun_azimuth_deg: sun_az,
        moon_altitude_deg: moon_alt,
        moon_azimuth_deg: moon_az,
        moon_illumination: moon_illumination_fraction(jd),
        milky_way_altitude_deg: mw_alt,
        milky_way_azimuth_deg: mw_az,
        milky_way_band: milky_way_band_points(jd, lat_deg, lon_deg),
    }
}

#[derive(Debug, Clone, Copy, Default)]
pub struct SkyEvents {
    pub sunrise: Option<f64>,
    pub sunset: Option<f64>,
    pub civil_dawn: Option<f64>,
    pub civil_dusk: Option<f64>,
    pub nautical_dawn: Option<f64>,
    pub nautical_dusk: Option<f64>,
    pub astronomical_dawn: Option<f64>,
    pub astronomical_dusk: Option<f64>,
    pub solar_noon: Option<f64>,
    pub moonrise: Option<f64>,
    pub moonset: Option<f64>,
    /// Золотой час: Солнце от −4° до +6°.
    pub golden_morning_start: Option<f64>,
    pub golden_morning_end: Option<f64>,
    pub golden_evening_start: Option<f64>,
    pub golden_evening_end: Option<f64>,
    /// Синий час: Солнце от −6° до −4°.
    pub blue_morning_start: Option<f64>,
    pub blue_morning_end: Option<f64>,
    pub blue_evening_start: Option<f64>,
    pub blue_evening_end: Option<f64>,
}

/// Моменты пересечения уровня `threshold` функцией `f` на отрезке [start, end] (секунды).
/// Возвращает (первое пересечение вверх, первое пересечение вниз).
fn find_crossings<F: Fn(f64) -> f64>(
    f: &F,
    start: f64,
    end: f64,
    threshold: f64,
) -> (Option<f64>, Option<f64>) {
    let window = (end - start).max(1.0);
    let step = (window / 144.0).clamp(5.0, 600.0);
    let mut rising = None;
    let mut setting = None;
    let mut t0 = start;
    let mut f0 = f(t0) - threshold;
    while t0 < end {
        let t1 = (t0 + step).min(end);
        let f1 = f(t1) - threshold;
        if (f0 <= 0.0 && f1 > 0.0) || (f0 >= 0.0 && f1 < 0.0) {
            let (mut a, mut b) = (t0, t1);
            let mut fa = f0;
            for _ in 0..32 {
                let m = 0.5 * (a + b);
                let fm = f(m) - threshold;
                if (fa <= 0.0) == (fm <= 0.0) {
                    a = m;
                    fa = fm;
                } else {
                    b = m;
                }
            }
            let tc = 0.5 * (a + b);
            if f1 > f0 {
                if rising.is_none() {
                    rising = Some(tc);
                }
            } else if setting.is_none() {
                setting = Some(tc);
            }
        }
        if t1 >= end {
            break;
        }
        t0 = t1;
        f0 = f1;
    }
    (rising, setting)
}

fn find_maximum<F: Fn(f64) -> f64>(f: &F, start: f64, end: f64) -> Option<f64> {
    if end <= start {
        return None;
    }
    let samples = 48usize;
    let step = (end - start) / samples as f64;
    let mut best_t = start;
    let mut best_v = f(start);
    for i in 1..=samples {
        let t = start + step * i as f64;
        let v = f(t);
        if v > best_v {
            best_v = v;
            best_t = t;
        }
    }
    let mut lo = (best_t - step).max(start);
    let mut hi = (best_t + step).min(end);
    for _ in 0..50 {
        let m1 = lo + (hi - lo) / 3.0;
        let m2 = hi - (hi - lo) / 3.0;
        if f(m1) < f(m2) {
            lo = m1;
        } else {
            hi = m2;
        }
    }
    Some(0.5 * (lo + hi))
}

fn sun_alt(unix: f64, lat: f64, lon: f64) -> f64 {
    sun_horizontal(julian_day(unix), lat, lon).0
}

fn moon_alt(unix: f64, lat: f64, lon: f64) -> f64 {
    moon_horizontal(julian_day(unix), lat, lon).0
}

/// События за окно [start_unix, end_unix] (обычно локальные сутки).
pub fn sky_events(lat_deg: f64, lon_deg: f64, start_unix: f64, end_unix: f64) -> SkyEvents {
    let sun = |t: f64| sun_alt(t, lat_deg, lon_deg);
    let (sunrise, sunset) = find_crossings(&sun, start_unix, end_unix, -0.8333);
    let (civil_dawn, civil_dusk) = find_crossings(&sun, start_unix, end_unix, -6.0);
    let (nautical_dawn, nautical_dusk) = find_crossings(&sun, start_unix, end_unix, -12.0);
    let (astronomical_dawn, astronomical_dusk) = find_crossings(&sun, start_unix, end_unix, -18.0);
    let solar_noon = find_maximum(&sun, start_unix, end_unix);
    let moon = |t: f64| moon_alt(t, lat_deg, lon_deg);
    let (moonrise, moonset) = find_crossings(&moon, start_unix, end_unix, -0.3);
    let (sun_rise_plus6, sun_set_plus6) = find_crossings(&sun, start_unix, end_unix, 6.0);
    let (sun_rise_minus4, sun_set_minus4) = find_crossings(&sun, start_unix, end_unix, -4.0);
    SkyEvents {
        sunrise,
        sunset,
        civil_dawn,
        civil_dusk,
        nautical_dawn,
        nautical_dusk,
        astronomical_dawn,
        astronomical_dusk,
        solar_noon,
        moonrise,
        moonset,
        golden_morning_start: sun_rise_minus4,
        golden_morning_end: sun_rise_plus6,
        golden_evening_start: sun_set_plus6,
        golden_evening_end: sun_set_minus4,
        blue_morning_start: civil_dawn,
        blue_morning_end: sun_rise_minus4,
        blue_evening_start: sun_set_minus4,
        blue_evening_end: civil_dusk,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn unix(iso: &str) -> f64 {
        // Мини-парсер ISO UTC "YYYY-MM-DDTHH:MM:SSZ" без внешних зависимостей.
        let (date, time) = iso.trim_end_matches('Z').split_once('T').unwrap();
        let (y, m, d): (i64, i64, i64) = {
            let p: Vec<i64> = date.split('-').map(|s| s.parse().unwrap()).collect();
            (p[0], p[1], p[2])
        };
        let (hh, mm, ss): (i64, i64, i64) = {
            let p: Vec<i64> = time.split(':').map(|s| s.parse().unwrap()).collect();
            (p[0], p[1], p[2])
        };
        // days_from_civil (Howard Hinnant)
        let y2 = if m <= 2 { y - 1 } else { y };
        let era = if y2 >= 0 { y2 } else { y2 - 399 } / 400;
        let yoe = y2 - era * 400;
        let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + d - 1;
        let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
        let days = era * 146097 + doe - 719468;
        (days * 86400 + hh * 3600 + mm * 60 + ss) as f64
    }

    fn assert_close(actual: f64, expected: f64, tol: f64, what: &str) {
        assert!(
            (actual - expected).abs() <= tol,
            "{what}: actual {actual:.4}, expected {expected:.4}, tol {tol}"
        );
    }

    #[test]
    fn sun_positions_match_reference() {
        // Эталон: astronomy-engine, observer 43.62N 40.30E, alt 2000 m.
        let lat = 43.62;
        let lon = 40.30;
        // Геометрические (без рефракции) высоты/азимуты.
        let cases = [
            ("2026-12-28T15:00:00Z", -12.321, 249.499),
            ("2026-07-15T20:00:00Z", -22.110, 338.682),
            ("2026-03-20T14:46:00Z", 7.256, 263.029),
        ];
        for (iso, exp_alt, exp_az) in cases {
            let jd = julian_day(unix(iso));
            let (alt, az) = sun_horizontal(jd, lat, lon);
            assert_close(alt, exp_alt, 0.4, &format!("sun alt {iso}"));
            assert_close(az, exp_az, 0.4, &format!("sun az {iso}"));
        }
    }

    #[test]
    fn moon_positions_and_illumination_match_reference() {
        let lat = 43.62;
        let lon = 40.30;
        let cases = [
            ("2026-12-28T15:00:00Z", -36.740, 27.021, 0.7280),
            ("2026-07-15T20:00:00Z", -17.465, 318.270, 0.0299),
            ("2026-03-20T14:46:00Z", 26.803, 258.736, 0.0327),
        ];
        for (iso, exp_alt, exp_az, exp_illum) in cases {
            let jd = julian_day(unix(iso));
            let (alt, az, _) = moon_horizontal(jd, lat, lon);
            let illum = moon_illumination_fraction(jd);
            assert_close(alt, exp_alt, 1.0, &format!("moon alt {iso}"));
            assert_close(az, exp_az, 1.2, &format!("moon az {iso}"));
            assert_close(illum, exp_illum, 0.04, &format!("moon illum {iso}"));
        }
    }

    #[test]
    fn events_match_reference_for_local_day() {
        // Локальные сутки 2026-12-28 (Москва, UTC+3): 2026-12-27T21:00Z..2026-12-28T21:00Z.
        let start = unix("2026-12-27T21:00:00Z");
        let end = unix("2026-12-28T21:00:00Z");
        let ev = sky_events(43.62, 40.30, start, end);
        let check = |actual: Option<f64>, exp_iso: &str, tol_s: f64, what: &str| {
            let actual = actual.unwrap_or_else(|| panic!("{what} не найдено"));
            let exp = unix(exp_iso);
            assert!(
                (actual - exp).abs() <= tol_s,
                "{what}: actual {} ({:.0}), expected {} ({:.0})",
                actual,
                actual - exp,
                exp,
                0
            );
        };
        check(ev.sunrise, "2026-12-28T04:52:11Z", 180.0, "sunrise");
        check(ev.sunset, "2026-12-28T13:48:27Z", 180.0, "sunset");
        check(ev.civil_dawn, "2026-12-28T04:18:46Z", 180.0, "civil_dawn");
        check(ev.civil_dusk, "2026-12-28T14:21:52Z", 180.0, "civil_dusk");
        check(
            ev.nautical_dawn,
            "2026-12-28T03:42:31Z",
            180.0,
            "nautical_dawn",
        );
        check(
            ev.nautical_dusk,
            "2026-12-28T14:58:06Z",
            180.0,
            "nautical_dusk",
        );
        check(
            ev.astronomical_dawn,
            "2026-12-28T03:07:38Z",
            180.0,
            "astronomical_dawn",
        );
        check(
            ev.astronomical_dusk,
            "2026-12-28T15:33:00Z",
            180.0,
            "astronomical_dusk",
        );
        check(ev.solar_noon, "2026-12-28T09:20:16Z", 120.0, "solar_noon");
        check(ev.moonrise, "2026-12-28T19:23:31Z", 900.0, "moonrise");
        check(ev.moonset, "2026-12-28T07:49:56Z", 900.0, "moonset");
    }

    #[test]
    fn dso_catalog_and_positions_match_reference() {
        let cat = dso_catalog();
        assert!(cat.len() >= 380, "catalog size {}", cat.len());
        let m31 = cat.iter().find(|d| d.id == "M31").expect("M31");
        assert!((m31.mag - 3.44).abs() < 0.01);
        assert_eq!(m31.constellation, "And");
        let jd = julian_day(unix("2026-12-28T15:00:00Z"));
        let pos = dso_positions(jd, 43.62, 40.30);
        assert_eq!(pos.len(), cat.len());
        let check = |id: &str, exp_alt: f64, exp_az: f64, tol: f64| {
            let idx = cat.iter().position(|d| d.id == id).unwrap();
            let p = pos[idx];
            assert_close(p.altitude_deg, exp_alt, tol, &format!("{id} alt"));
            assert_close(p.azimuth_deg, exp_az, tol, &format!("{id} az"));
        };
        check("M31", 83.452, 108.196, 1.0);
        check("M42", 2.446, 99.821, 1.2);
        check("M45", 41.761, 95.406, 1.0);
    }

    #[test]
    fn golden_and_blue_hour_boundaries_match_reference() {
        let start = unix("2026-12-27T21:00:00Z");
        let end = unix("2026-12-28T21:00:00Z");
        let ev = sky_events(43.62, 40.30, start, end);
        let check = |actual: Option<f64>, exp_iso: &str, tol_s: f64, what: &str| {
            let actual = actual.unwrap_or_else(|| panic!("{what} не найдено"));
            let exp = unix(exp_iso);
            assert!(
                (actual - exp).abs() <= tol_s,
                "{what}: actual-exp = {:.0} s",
                actual - exp
            );
        };
        check(
            ev.golden_morning_start,
            "2026-12-28T04:31:15Z",
            180.0,
            "golden_morning_start",
        );
        check(
            ev.golden_morning_end,
            "2026-12-28T05:38:25Z",
            180.0,
            "golden_morning_end",
        );
        check(
            ev.golden_evening_start,
            "2026-12-28T13:02:12Z",
            180.0,
            "golden_evening_start",
        );
        check(
            ev.golden_evening_end,
            "2026-12-28T14:09:22Z",
            180.0,
            "golden_evening_end",
        );
        check(
            ev.blue_morning_start,
            "2026-12-28T04:18:46Z",
            180.0,
            "blue_morning_start",
        );
        check(
            ev.blue_evening_end,
            "2026-12-28T14:21:52Z",
            180.0,
            "blue_evening_end",
        );
    }
}

#[cfg(test)]
mod constellation_ru_tests {
    use super::*;
    use std::collections::HashSet;

    #[test]
    fn all_catalog_constellations_have_russian_names() {
        let mut unique = HashSet::new();
        for d in dso_catalog() {
            let ru = constellation_ru(&d.constellation);
            assert!(
                !ru.is_empty(),
                "нет русского названия для {} ({})",
                d.constellation,
                d.id
            );
            unique.insert(d.constellation.as_str());
        }
        assert!(unique.len() >= 40, "созвездий в каталоге: {}", unique.len());
        assert_eq!(constellation_ru("And"), "Андромеда");
        assert_eq!(constellation_ru("Ori"), "Орион");
        assert_eq!(constellation_ru("UMa"), "Большая Медведица");
        assert_eq!(constellation_ru("XXX"), "");
    }
}

#[cfg(test)]
mod milky_way_band_tests {
    use super::*;

    #[test]
    fn band_line_passes_through_galactic_center_and_closes() {
        let jd = julian_day(1798485000.0);
        let (lat, lon) = (43.62, 40.30);
        let band = milky_way_band_points(jd, lat, lon);
        assert_eq!(band.len(), 73);
        assert!((band[0].altitude_deg - band[72].altitude_deg).abs() < 1e-6);
        assert!((band[0].azimuth_deg - band[72].azimuth_deg).abs() < 1e-6);
        assert!(band
            .iter()
            .all(|p| p.altitude_deg.is_finite() && p.altitude_deg.abs() <= 90.0));
        let (center_alt, center_az) = milky_way_horizontal(jd, lat, lon);
        let p0 = band[0];
        let d_az = ((p0.azimuth_deg - center_az + 540.0) % 360.0) - 180.0;
        assert!(
            d_az.abs() < 0.2,
            "азимут центра Галактики: {} vs {}",
            p0.azimuth_deg,
            center_az
        );
        assert!(
            (p0.altitude_deg - center_alt).abs() < 0.2,
            "высота центра Галактики: {} vs {}",
            p0.altitude_deg,
            center_alt
        );
        let s = sky_state(1798485000.0, lat, lon);
        assert_eq!(s.milky_way_band.len(), 73);
    }
}

#[cfg(test)]
mod constellation_data_tests {
    use super::*;
    use std::collections::HashSet;

    #[test]
    fn minimal_constellations_and_brightest_stars_are_complete() {
        let segs = constellation_lines();
        assert!(segs.len() >= 700, "segments {}", segs.len());
        assert!(segs.iter().all(|s| s.a.ra_deg >= 0.0
            && s.a.ra_deg < 360.0
            && s.b.ra_deg >= 0.0
            && s.b.ra_deg < 360.0
            && s.a.dec_deg.abs() <= 90.0
            && s.b.dec_deg.abs() <= 90.0));
        let cons: HashSet<&str> = segs.iter().map(|s| s.constellation.as_str()).collect();
        // 88 созвездий; Змея (Ser) может быть представлена одной или двумя частями.
        assert!(cons.len() >= 88, "constellations {}", cons.len());

        let stars = brightest_stars();
        assert_eq!(stars.len(), 88);
        let star_cons: HashSet<&str> = stars.iter().map(|s| s.constellation.as_str()).collect();
        assert_eq!(star_cons.len(), 88);
        let sirius = stars.iter().find(|s| s.constellation == "CMa").unwrap();
        assert_eq!(sirius.name, "Sirius");
        assert!((sirius.mag + 1.44).abs() < 0.1);
        assert!((sirius.eq.ra_deg - 101.287).abs() < 0.2);
        let orion = stars.iter().find(|s| s.constellation == "Ori").unwrap();
        assert!(
            orion.mag < 1.0,
            "ярчайшая звезда Ориона: {} {}",
            orion.name,
            orion.mag
        );
        let (alt, az) = equatorial_to_horizontal(sirius.eq, 43.62, 40.30, julian_day(1798485000.0));
        assert!(alt.is_finite() && (0.0..360.0).contains(&az));
    }
}

#[cfg(test)]
mod planet_tests {
    use super::*;

    #[test]
    fn planets_match_reference_positions() {
        let jd = julian_day(1_798_470_000.0); // 2026-12-28T15:00:00Z
        let (lat, lon) = (43.62, 40.30);
        let planets = planet_positions(jd, lat, lon);
        assert_eq!(planets.len(), 7);
        let reference = [
            ("mercury", -14.54, 249.87),
            ("venus", -40.79, 291.82),
            ("mars", -31.99, 23.67),
            ("jupiter", -24.86, 36.12),
            ("saturn", 47.04, 171.01),
            ("uranus", 36.99, 96.41),
            ("neptune", 45.80, 180.43),
        ];
        for (p, (id, alt, az)) in planets.iter().zip(reference.iter()) {
            assert_eq!(p.id, *id);
            assert!(
                (p.altitude_deg - alt).abs() < 0.8,
                "{} alt {} vs {}",
                id,
                p.altitude_deg,
                alt
            );
            let d_az = ((p.azimuth_deg - az + 540.0) % 360.0) - 180.0;
            assert!(d_az.abs() < 0.8, "{} az {} vs {}", id, p.azimuth_deg, az);
            assert!(!p.name_ru.is_empty() && !p.symbol.is_empty());
        }
    }
}
