# Лицензии данных созвездий и звёзд

Файлы `src/constellation_lines.csv` и `src/brightest_stars.csv` сгенерированы для
Ultralight Maps и используются в `astro-core` для минимального отображения созвездий и
ярчайших звёзд на профиле горизонта.

## Линии созвездий (`constellation_lines.csv`)

Источник: d3-celestial, `data/constellations.lines.json`
(https://github.com/ofrohn/d3-celestial), лицензия **BSD-3-Clause**:

```
Copyright (c) 2015, Olaf Frohn
All rights reserved.

Redistribution and use in source and binary forms, with or without modification, are
permitted provided that the following conditions are met:
1. Redistributions of source code must retain the above copyright notice, this list of
   conditions and the following disclaimer.
2. Redistributions in binary form must reproduce the above copyright notice, this list of
   conditions and the following disclaimer in the documentation and/or other materials
   provided with the distribution.
3. Neither the name of the copyright holder nor the names of its contributors may be used
   to endorse or promote products derived from this software without specific prior written
   permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND ANY EXPRESS
OR IMPLIED WARRANTIES ... (полный текст лицензии — в репозитории d3-celestial, LICENSE).
```

Данные преобразованы в таблицу отрезков `созвездие;ra1;dec1;ra2;dec2` (RA/Dec в градусах,
J2000; RA нормализована в 0..360°).

## Ярчайшие звёзды созвездий (`brightest_stars.csv`)

Источник: HYG Database v4.1 (Astronomy Nexus, https://github.com/astronexus/HYG-Database,
актуальное зеркало https://codeberg.org/astronexus/hyg), лицензия **CC BY-SA 4.0**
(https://creativecommons.org/licenses/by-sa/4.0/). Для каждого из 88 созвездий взята
звезда с минимальной видимой величиной `mag`; поля: `con;name;ra_deg;dec_deg;mag`
(имя — собственное название либо обозначение Байера греческой буквой с кодом созвездия,
например `α Ant`). Производная таблица распространяется на условиях CC BY-SA 4.0.
