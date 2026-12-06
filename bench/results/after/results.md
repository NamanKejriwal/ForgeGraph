| Scenario | Targets | ForgeGraph median (min–max) ms | Plain javac median ms | Targets rebuilt | Rebuilt % | Correct |
|---|---:|---:|---:|---:|---:|---|
| clean build | 10 | 457 (442–466) | 354 | 10 | 100% | yes |
| no change | 10 | 117 (117–120) | 354 | 0 | 0% | yes |
| code edit, top-layer target | 10 | 326 (295–330) | 354 | 1 | 10% | yes |
| code edit, t000 | 10 | 468 (460–523) | 354 | 9 | 90% | yes |
| comment edit, t000 | 10 | 462 (461–480) | 354 | 9 | 90% | yes |
| clean build | 50 | 696 (682–714) | 555 | 50 | 100% | yes |
| no change | 50 | 149 (146–156) | 555 | 0 | 0% | yes |
| code edit, top-layer target | 50 | 331 (317–333) | 555 | 1 | 2% | yes |
| code edit, t000 | 50 | 512 (508–545) | 555 | 15 | 30% | yes |
| comment edit, t000 | 50 | 516 (507–525) | 555 | 15 | 30% | yes |
| clean build | 200 | 1565 (1509–1681) | 1004 | 200 | 100% | yes |
| no change | 200 | 206 (205–209) | 1004 | 0 | 0% | yes |
| code edit, top-layer target | 200 | 402 (396–417) | 1004 | 1 | 1% | yes |
| code edit, t000 | 200 | 605 (598–628) | 1004 | 15 | 8% | yes |
| comment edit, t000 | 200 | 607 (589–637) | 1004 | 15 | 8% | yes |
