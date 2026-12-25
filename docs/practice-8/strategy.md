### Тренд покрытия (шаг 4)

Взято три успешных прогона CI и подсчитаны branch coverage по артефактам `jacoco-<service>` по `counter type="BRANCH"`. В скобках - `covered/total`.

| Прогон CI | gateway | switch | authorization | card-management |
|---|---:|---:|---:|---:|
| [#35](https://github.com/LektonSoftwareTestingCourse/PracticNikitaBushkov/actions/runs/51663986837) | 21.69% (36/166) | 81.94% (59/72) | 17.59% (19/108) | 16.89% (37/219) |
| [#37](https://github.com/LektonSoftwareTestingCourse/PracticNikitaBushkov/actions/runs/51742167560) | 21.69% (36/166) | 81.94% (59/72) | 17.59% (19/108) | 16.89% (37/219) |
| [#38](https://github.com/LektonSoftwareTestingCourse/PracticNikitaBushkov/actions/runs/51744727797) | 21.69% (36/166) | 81.94% (59/72) | 17.59% (19/108) | 16.89% (37/219) |

За три прогона покрытие не изменилось - новых unit-тестов между ними не было. Лучше всего выглядит `switch` (81.94%), а у `gateway` (21.69%), `authorization` (17.59%) и `card-management` (16.89%) branch coverage низкий. JaCoCo собирается только по unit-прогону в `java-services`, покрытие интеграционных и E2E-прогонов не объединяется, поэтому реальные дыры могут быть меньше, чем показывают цифры. Тренд плоский, но это не повод считать тесты достаточными: по закону Гудхарта процент покрытия нужно смотреть вместе с качеством самих проверок и найденными дефектами.
