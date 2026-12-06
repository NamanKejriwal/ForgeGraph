| Scenario | Targets | ForgeGraph median (min–max) ms | Plain javac median ms | Targets rebuilt | Rebuilt % | Correct |
|---|---:|---:|---:|---:|---:|---|
| clean build | 10 | 1895 (1723–2052) | 390 | 10 | 100% | yes |
| no change | 10 | 115 (107–126) | 390 | 0 | 0% | yes |
| code edit, top-layer target | 10 | 387 (363–516) | 390 | 1 | 10% | yes |
| code edit, t000 | 10 | 1667 (1499–1776) | 390 | 9 | 90% | yes |
| comment edit, t000 | 10 | 1513 (1498–1768) | 390 | 9 | 90% | yes |
| clean build | 50 | 8135 (6452–8640) | 534 | 50 | 100% | yes |
| no change | 50 | 161 (155–175) | 534 | 0 | 0% | yes |
| code edit, top-layer target | 50 | 533 (527–663) | 534 | 1 | 2% | yes |
| code edit, t000 | 50 | 2642 (2538–2656) | 534 | 15 | 30% | yes |
| comment edit, t000 | 50 | 2988 (2844–3186) | 534 | 15 | 30% | yes |
| clean build | 200 | 32685 (27555–35036) | 1224 | 200 | 100% | yes |
| no change | 200 | 269 (248–299) | 1224 | 0 | 0% | yes |
| code edit, top-layer target | 200 | 649 (612–854) | 1224 | 1 | 1% | yes |
| code edit, t000 | 200 | 2885 (2755–3027) | 1224 | 15 | 8% | yes |
| comment edit, t000 | 200 | 3062 (2938–5396) | 1224 | 15 | 8% | yes |
