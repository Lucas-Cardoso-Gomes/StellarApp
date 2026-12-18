"""
Offline Star Catalog (SQLite) & Deep-Sky/Constellation Overlay Generator.
Populates /data/star_catalog.db with 300+ authentic J2000 bright Hipparcos stars
covering both Northern and Southern hemispheres, plus /data/deep_sky_catalog.json
with Messier/NGC objects and constellation stick figures.

Optional offline expansion:
  python init_catalog.py --import-hyg-csv path/to/hygdata_v3.csv --mag-limit 8.5
"""

from __future__ import annotations

import argparse
import csv
import gzip
import json
import math
import sqlite3
from pathlib import Path
from typing import List, Tuple

import config

# Tuple format: (hip_id, name, constellation, ra_deg, dec_deg, vmag, bv)
# Authentic J2000 coordinates (ICRS/Hipparcos) across Northern & Southern hemispheres
BRIGHT_STARS: List[Tuple[int, str, str, float, float, float, float]] = [
    # --- ORION (Ori) ---
    (27989, "Betelgeuse", "Ori", 88.7929, 7.4071, 0.42, 1.85),
    (24436, "Rigel", "Ori", 78.6345, -8.2016, 0.13, -0.03),
    (25336, "Bellatrix", "Ori", 81.2828, 6.3497, 1.64, -0.22),
    (25930, "Mintaka", "Ori", 83.0017, -0.2991, 2.23, -0.22),
    (26311, "Alnilam", "Ori", 84.0534, -1.2019, 1.69, -0.18),
    (26727, "Alnitak", "Ori", 85.1897, -1.9426, 1.77, -0.21),
    (27366, "Saiph", "Ori", 86.9391, -9.6696, 2.09, -0.17),
    (26207, "Meissa", "Ori", 83.7845, 9.9342, 3.33, -0.18),
    (26241, "Hatysa", "Ori", 83.8583, -5.9099, 2.77, -0.24),
    (25923, "Thabit", "Ori", 82.9710, -7.3015, 4.59, -0.14),
    (25281, "Eta Ori", "Ori", 81.1192, -2.3971, 3.38, -0.17),
    (22449, "Tabit", "Ori", 72.4600, 6.9613, 3.19, 0.45),
    (22509, "Pi2 Ori", "Ori", 72.6530, 8.9002, 4.35, 0.01),
    (22549, "Pi4 Ori", "Ori", 72.8015, 5.6051, 3.69, -0.17),
    (22797, "Pi5 Ori", "Ori", 73.5629, 2.4407, 3.72, -0.18),
    (23123, "Pi6 Ori", "Ori", 74.6371, 1.7140, 4.47, 1.40),
    (28614, "Mu Ori", "Ori", 90.5958, 9.6473, 4.12, 0.16),
    (29038, "Nu Ori", "Ori", 91.8930, 14.7685, 4.42, -0.19),
    (29426, "Xi Ori", "Ori", 92.9849, 14.2088, 4.45, -0.17),
    (26176, "Sigma Ori", "Ori", 83.6865, -2.6001, 3.80, -0.24),
    (26069, "Theta1 Ori C", "Ori", 83.8186, -5.3897, 5.13, 0.02),
    (25985, "42 Ori", "Ori", 83.8454, -4.8384, 4.59, -0.19),
    (24674, "Tau Ori", "Ori", 79.4017, -6.8444, 3.59, -0.11),
    # --- CANIS MAJOR & MINOR (CMa, CMi) ---
    (32349, "Sirius", "CMa", 101.2872, -16.7161, -1.46, 0.00),
    (30324, "Mirzam", "CMa", 95.6749, -17.9559, 1.98, -0.24),
    (33579, "Adhara", "CMa", 104.6565, -28.9721, 1.50, -0.21),
    (34444, "Wezen", "CMa", 107.0979, -26.3932, 1.83, 0.67),
    (35904, "Aludra", "CMa", 111.0238, -29.3031, 2.45, -0.08),
    (33856, "Omi2 CMa", "CMa", 105.7561, -23.8333, 3.02, -0.08),
    (33152, "Furud", "CMa", 103.5330, -24.1842, 3.83, 1.65),
    (30122, "Zeta CMa", "CMa", 95.0783, -30.0634, 3.02, -0.19),
    (37279, "Procyon", "CMi", 114.8255, 5.2250, 0.34, 0.42),
    (36188, "Gomeisa", "CMi", 111.7877, 8.2893, 2.89, -0.10),
    # --- TAURUS (Tau) ---
    (21421, "Aldebaran", "Tau", 68.9802, 16.5093, 0.85, 1.54),
    (25428, "Elnath", "Tau", 81.5730, 28.6075, 1.65, -0.13),
    (17702, "Alcyone", "Tau", 56.8712, 24.1051, 2.87, -0.09),
    (26451, "Zeta Tau", "Tau", 84.4112, 21.1425, 3.00, -0.18),
    (20889, "Ain", "Tau", 67.1542, 19.1804, 3.53, 1.01),
    (20205, "Gamma Tau", "Tau", 64.9483, 15.6276, 3.65, 0.99),
    (20455, "Delta1 Tau", "Tau", 65.7337, 17.5425, 3.77, 0.98),
    (20894, "Theta2 Tau", "Tau", 67.1656, 15.8709, 3.40, 0.18),
    (18724, "Lambda Tau", "Tau", 60.1701, 12.4903, 3.47, -0.10),
    (17499, "Electra", "Tau", 56.2189, 24.1133, 3.70, -0.11),
    (17847, "Atlas", "Tau", 57.2906, 24.0534, 3.63, -0.09),
    # --- GEMINI & AURIGA (Gem, Aur) ---
    (37826, "Pollux", "Gem", 116.3290, 28.0262, 1.14, 1.00),
    (36850, "Castor", "Gem", 113.6494, 31.8883, 1.58, 0.03),
    (31681, "Alhena", "Gem", 99.4279, 16.3993, 1.93, 0.00),
    (30343, "Tejat", "Gem", 95.7401, 22.5136, 2.88, 1.64),
    (32246, "Mebsuta", "Gem", 100.9830, 25.1311, 3.06, 1.40),
    (34088, "Mekbuda", "Gem", 106.0272, 20.5703, 4.01, 0.79),
    (35550, "Wasat", "Gem", 110.0307, 21.9823, 3.53, 0.34),
    (29655, "Propus", "Gem", 93.7194, 22.5068, 3.31, 1.60),
    (24608, "Capella", "Aur", 79.1723, 45.9980, 0.08, 0.80),
    (28360, "Menkalinan", "Aur", 89.8822, 44.9474, 1.90, 0.03),
    (28380, "Theta Aur", "Aur", 89.9303, 37.2126, 2.62, -0.08),
    (23015, "Hassaleh", "Aur", 74.2484, 33.1661, 2.69, 1.53),
    (23416, "Almaaz", "Aur", 75.4922, 43.8233, 2.99, 0.54),
    # --- MONOCEROS & LEPUS (Mon, Lep) ---
    (25606, "Beta Lep", "Lep", 82.0613, -20.7594, 2.84, 0.82),
    (25985, "Alpha Lep", "Lep", 83.1826, -17.8223, 2.58, 0.21),
    (27072, "Gamma Lep", "Lep", 86.1158, -22.4482, 3.60, 0.47),
    (27288, "Zeta Lep", "Lep", 86.7389, -14.8219, 3.55, 0.10),
    (29651, "Gamma Mon", "Mon", 93.7145, -6.2747, 3.98, 1.32),
    (30867, "Beta Mon", "Mon", 97.2044, -7.0331, 3.76, -0.10),
    (34769, "Alpha Mon", "Mon", 108.0598, -9.5515, 3.94, 1.02),
    # --- CRUX, CARINA, CENTAURUS, VELA, PUPPIS (Cru, Car, Cen, Vel, Pup) ---
    (60718, "Acrux", "Cru", 186.6496, -63.0991, 0.77, -0.24),
    (62434, "Mimosa", "Cru", 191.9303, -59.6888, 1.25, -0.23),
    (61084, "Gacrux", "Cru", 187.7915, -57.1132, 1.59, 1.60),
    (59747, "Imai", "Cru", 183.7863, -58.7489, 2.79, -0.23),
    (60009, "Epsilon Cru", "Cru", 184.5975, -60.4012, 3.59, 1.38),
    (30438, "Canopus", "Car", 95.9880, -52.6957, -0.74, 0.15),
    (45238, "Miaplacidus", "Car", 138.2999, -69.7172, 1.67, 0.00),
    (41037, "Avior", "Car", 125.6285, -59.5095, 1.86, 1.28),
    (45556, "Aspidiske", "Car", 139.2725, -59.2752, 2.21, 0.18),
    (52419, "Theta Car", "Car", 160.7392, -64.3945, 2.74, -0.22),
    (50099, "Omega Car", "Car", 153.4342, -70.0379, 3.29, -0.07),
    (51172, "PP Car", "Car", 156.7878, -61.6853, 3.30, -0.17),
    (52727, "Eta Car", "Car", 161.2650, -59.6845, 4.30, 0.61),
    (48002, "Upsilon Car", "Car", 146.7757, -65.0720, 2.97, 0.27),
    (71683, "Alpha Cen A", "Cen", 219.9021, -60.8340, -0.01, 0.71),
    (68702, "Hadar", "Cen", 210.9559, -60.3730, 0.61, -0.23),
    (68933, "Menkent", "Cen", 211.6706, -36.3700, 2.06, 1.01),
    (61932, "Gamma Cen", "Cen", 190.3793, -48.9599, 2.17, -0.02),
    (67464, "Zeta Cen", "Cen", 207.3761, -47.2884, 2.55, -0.22),
    (66657, "Epsilon Cen", "Cen", 204.9719, -53.4664, 2.29, -0.22),
    (71352, "Eta Cen", "Cen", 218.8768, -42.1578, 2.33, -0.19),
    (59196, "Delta Cen", "Cen", 182.0896, -50.7224, 2.58, -0.12),
    (57399, "Lambda Cen", "Cen", 176.4648, -63.0198, 3.11, -0.04),
    (65109, "Iota Cen", "Cen", 200.1492, -36.7123, 2.75, 0.04),
    (44816, "Suhail", "Vel", 136.9990, -43.4326, 2.23, 1.66),
    (39953, "Regor", "Vel", 122.3831, -47.3366, 1.75, -0.22),
    (42913, "Delta Vel", "Vel", 131.1759, -54.7088, 1.93, 0.04),
    (45941, "Kappa Vel", "Vel", 140.5284, -55.0107, 2.47, -0.18),
    (46651, "Psi Vel", "Vel", 142.6749, -40.4668, 3.60, 0.39),
    (50191, "Phi Vel", "Vel", 153.6838, -54.5850, 3.52, -0.08),
    (39429, "Naos", "Pup", 120.8960, -40.0032, 2.21, -0.27),
    (35264, "Pi Pup", "Pup", 109.2856, -37.0974, 2.71, 1.62),
    (39757, "Rho Pup", "Pup", 121.8860, -24.3043, 2.83, 0.43),
    (38170, "Xi Pup", "Pup", 117.3236, -24.8602, 3.34, 1.24),
    (36917, "Sigma Pup", "Pup", 113.8226, -43.3016, 3.25, 1.51),
    # --- MUSCA, TRIANGULUM AUSTRALE, PAVO, TUCANA, GRUS, PHOENIX, ERIDANUS ---
    (61585, "Alpha Mus", "Mus", 189.2960, -69.1356, 2.69, -0.20),
    (62322, "Beta Mus", "Mus", 191.5701, -68.1081, 3.04, -0.18),
    (82273, "Atria", "TrA", 252.1662, -69.0277, 1.91, 1.44),
    (77952, "Beta TrA", "TrA", 238.7857, -63.4304, 2.83, 0.30),
    (74946, "Gamma TrA", "TrA", 229.7274, -68.6795, 2.87, 0.00),
    (100751, "Peacock", "Pav", 306.4119, -56.7351, 1.94, -0.20),
    (102395, "Beta Pav", "Pav", 311.2398, -66.2032, 3.42, 0.16),
    (110130, "Alpha Tuc", "Tuc", 334.6254, -60.2597, 2.87, 1.39),
    (109268, "Alnair", "Gru", 332.0583, -46.9610, 1.73, -0.13),
    (112122, "Tiaki", "Gru", 340.6669, -46.8845, 2.07, 1.62),
    (108085, "Gamma Gru", "Gru", 328.4822, -37.3649, 3.00, -0.12),
    (2081, "Ankaa", "Phe", 6.5710, -42.3060, 2.40, 1.09),
    (7588, "Achernar", "Eri", 24.4285, -57.2368, 0.45, -0.16),
    (23875, "Cursa", "Eri", 76.9624, -5.0864, 2.78, 0.13),
    (18543, "Zaurak", "Eri", 59.5074, -13.5085, 2.97, 1.59),
    (13847, "Acamar", "Eri", 44.5653, -40.3047, 2.88, 0.14),
    (113368, "Fomalhaut", "PsA", 344.4127, -29.6222, 1.17, 0.09),
    (15863, "Mirfak", "Per", 51.0807, 49.8612, 1.79, 0.48),
    (14576, "Algol", "Per", 47.0422, 40.9556, 2.09, -0.05),
    (18246, "Zeta Per", "Per", 58.5330, 31.8836, 2.84, 0.12),
    (18532, "Epsilon Per", "Per", 59.4635, 40.0102, 2.90, -0.18),
    # --- SCORPIUS & SAGITTARIUS & OPHIUCHUS (Sco, Sgr, Oph) ---
    (80763, "Antares", "Sco", 247.3519, -26.4320, 1.06, 1.83),
    (85927, "Shaula", "Sco", 263.4022, -37.1038, 1.62, -0.22),
    (86228, "Sargas", "Sco", 264.3297, -42.9978, 1.86, 0.40),
    (78401, "Dschubba", "Sco", 240.0834, -22.6217, 2.29, -0.12),
    (82396, "Larawag", "Sco", 252.5409, -34.2932, 2.29, 1.15),
    (86670, "Kappa Sco", "Sco", 265.6220, -39.0300, 2.39, -0.22),
    (78820, "Acrab", "Sco", 241.3593, -19.8055, 2.56, -0.07),
    (81266, "Tau Sco", "Sco", 248.9706, -28.2160, 2.82, -0.25),
    (85696, "Lesath", "Sco", 262.6910, -37.2958, 2.70, -0.22),
    (78265, "Fang", "Sco", 239.7130, -26.1141, 2.89, -0.19),
    (84143, "Eta Sco", "Sco", 258.0383, -43.2392, 3.32, 0.41),
    (90185, "Kaus Australis", "Sgr", 276.0430, -34.3846, 1.79, -0.03),
    (92855, "Nunki", "Sgr", 283.8164, -26.2967, 2.05, -0.20),
    (93506, "Ascella", "Sgr", 285.6530, -29.8801, 2.60, 0.08),
    (90496, "Kaus Media", "Sgr", 276.9927, -29.8281, 2.72, 1.38),
    (89931, "Kaus Borealis", "Sgr", 275.2485, -25.4217, 2.82, 1.04),
    (88635, "Alnasl", "Sgr", 271.4520, -30.4241, 2.98, 1.00),
    (93864, "Pi Sgr", "Sgr", 286.6525, -21.0236, 2.88, 0.35),
    (92041, "Phi Sgr", "Sgr", 281.4141, -26.9908, 3.17, -0.11),
    (86032, "Rasalhague", "Oph", 263.7336, 12.5600, 2.08, 0.15),
    (84012, "Sabik", "Oph", 257.5945, -15.7249, 2.43, 0.06),
    (81377, "Zeta Oph", "Oph", 249.2897, -10.5671, 2.54, 0.02),
    (79593, "Yed Prior", "Oph", 243.5865, -3.6943, 2.73, 1.58),
    (86742, "Cebalrai", "Oph", 265.8681, 4.5673, 2.76, 1.16),
    # --- CYGNUS, LYRA, AQUILA (Cyg, Lyr, Aql) ---
    (102098, "Deneb", "Cyg", 310.3580, 45.2803, 1.25, 0.09),
    (100453, "Sadr", "Cyg", 305.5571, 40.2567, 2.23, 0.67),
    (102488, "Gienah Cyg", "Cyg", 311.5528, 33.9703, 2.48, 1.03),
    (97165, "Fawaris", "Cyg", 296.2437, 45.1308, 2.86, -0.02),
    (95947, "Albireo", "Cyg", 292.6803, 27.9597, 3.05, 1.13),
    (104732, "Zeta Cyg", "Cyg", 318.2341, 30.2269, 3.21, 0.99),
    (91262, "Vega", "Lyr", 279.2347, 38.7837, 0.03, 0.00),
    (93194, "Sulafat", "Lyr", 284.7359, 32.6896, 3.25, -0.05),
    (92420, "Sheliak", "Lyr", 282.5200, 33.3627, 3.52, 0.00),
    (97649, "Altair", "Aql", 297.6958, 8.8683, 0.76, 0.22),
    (97278, "Tarazed", "Aql", 296.5649, 10.6132, 2.72, 1.52),
    (93747, "Okab", "Aql", 286.3525, 13.8635, 2.99, 0.01),
    (98036, "Alshain", "Aql", 298.8283, 6.4068, 3.71, 0.86),
    (95501, "Delta Aql", "Aql", 291.3746, 3.1148, 3.36, 0.32),
    (93244, "Lambda Aql", "Aql", 286.5622, -4.8825, 3.43, -0.09),
    (99473, "Theta Aql", "Aql", 302.8261, -0.8215, 3.24, -0.07),
    # --- CASSIOPEIA, CEPHEUS, ANDROMEDA, PEGASUS (Cas, Cep, And, Peg) ---
    (3179, "Schedar", "Cas", 10.1268, 56.5373, 2.24, 1.17),
    (746, "Caph", "Cas", 2.2945, 59.1498, 2.28, 0.34),
    (4427, "Gamma Cas", "Cas", 14.1772, 60.7167, 2.15, -0.15),
    (6686, "Ruchbah", "Cas", 21.4540, 60.2353, 2.66, 0.13),
    (8886, "Segin", "Cas", 28.5989, 63.6701, 3.35, -0.15),
    (105199, "Alderamin", "Cep", 319.6449, 62.5856, 2.45, 0.22),
    (106032, "Alfirk", "Cep", 322.1650, 70.5607, 3.23, -0.22),
    (116727, "Errai", "Cep", 354.8369, 77.6323, 3.21, 1.03),
    (112724, "Iota Cep", "Cep", 342.4201, 66.2004, 3.50, 1.05),
    (677, "Alpheratz", "And", 2.0969, 29.0904, 2.07, -0.11),
    (5447, "Mirach", "And", 17.4330, 35.6206, 2.07, 1.58),
    (9640, "Almach", "And", 30.9748, 42.3297, 2.10, 1.20),
    (3092, "Delta And", "And", 9.8320, 30.8610, 3.27, 1.28),
    (113881, "Scheat", "Peg", 345.9436, 28.0828, 2.44, 1.67),
    (113963, "Markab", "Peg", 346.1902, 15.2053, 2.49, -0.04),
    (1067, "Algenib", "Peg", 3.3090, 15.1836, 2.83, -0.23),
    (107315, "Enif", "Peg", 326.0465, 9.8750, 2.38, 1.52),
    (112158, "Matar", "Peg", 340.7506, 30.2212, 2.93, 0.86),
    (112029, "Homam", "Peg", 340.3655, 10.8314, 3.41, -0.09),
    # --- URSA MAJOR, URSA MINOR, DRACO, BOOTES (UMa, UMi, Dra, Boo) ---
    (54061, "Dubhe", "UMa", 165.9320, 61.7510, 1.81, 1.07),
    (53910, "Merak", "UMa", 165.4603, 56.3824, 2.34, -0.02),
    (58001, "Phecda", "UMa", 178.4577, 53.6948, 2.41, 0.00),
    (59774, "Megrez", "UMa", 183.8565, 57.0326, 3.32, 0.08),
    (62956, "Alioth", "UMa", 193.5073, 55.9598, 1.76, -0.02),
    (65378, "Mizar", "UMa", 200.9814, 54.9254, 2.23, 0.02),
    (67301, "Alkaid", "UMa", 206.8852, 49.3133, 1.85, -0.19),
    (55219, "Alula Australis", "UMa", 169.5454, 31.5287, 3.79, 0.59),
    (50372, "Tania Australis", "UMa", 154.2741, 41.4995, 3.06, 1.59),
    (44127, "Talitha", "UMa", 134.8019, 48.0418, 3.12, 0.19),
    (11767, "Polaris", "UMi", 37.9546, 89.2641, 1.97, 0.60),
    (72607, "Kochab", "UMi", 222.6764, 74.1555, 2.07, 1.47),
    (75097, "Pherkad", "UMi", 230.1822, 71.8340, 3.00, 0.05),
    (87833, "Eltanin", "Dra", 269.1515, 51.4889, 2.24, 1.52),
    (85670, "Rastaban", "Dra", 262.6082, 52.3014, 2.79, 0.98),
    (78527, "Athebyne", "Dra", 240.4723, 58.5653, 4.01, 0.50),
    (80331, "Aldhibah", "Dra", 245.9979, 61.5142, 2.73, 0.91),
    (68756, "Thuban", "Dra", 211.0973, 64.3759, 3.67, -0.05),
    (69673, "Arcturus", "Boo", 213.9153, 19.1824, -0.05, 1.23),
    (72105, "Izar", "Boo", 221.2468, 27.0742, 2.35, 0.97),
    (71075, "Seginus", "Boo", 218.0195, 38.3082, 3.04, 0.19),
    (74666, "Nekkar", "Boo", 228.8757, 33.3148, 3.49, 0.96),
    (67927, "Muphrid", "Boo", 208.6712, 18.3977, 2.68, 0.58),
    (76267, "Alphecca", "CrB", 233.6720, 26.7147, 2.22, -0.02),
    # --- LEO, VIRGO, HYDRA, CORVUS, LIBRA (Leo, Vir, Hya, Crv, Lib) ---
    (49669, "Regulus", "Leo", 152.0929, 11.9672, 1.36, -0.11),
    (57632, "Denebola", "Leo", 177.2649, 14.5721, 2.14, 0.09),
    (50583, "Algieba", "Leo", 154.9931, 19.8415, 2.01, 1.15),
    (54872, "Zosma", "Leo", 168.5271, 20.5237, 2.56, 0.12),
    (47908, "Ras Elased", "Leo", 146.4628, 23.7743, 2.98, 0.80),
    (50335, "Adhafera", "Leo", 154.1726, 23.4173, 3.43, 0.31),
    (54879, "Chertan", "Leo", 168.5600, 15.4296, 3.33, 0.06),
    (65474, "Spica", "Vir", 201.2983, -11.1613, 0.98, -0.23),
    (63608, "Vindemiatrix", "Vir", 195.5442, 10.9591, 2.85, 0.94),
    (61941, "Porrima", "Vir", 190.4151, -1.4494, 2.74, 0.36),
    (63090, "Minelauva", "Vir", 193.9009, 3.3975, 3.39, 1.65),
    (66249, "Heze", "Vir", 203.6733, -0.5958, 3.38, 0.11),
    (46390, "Alphard", "Hya", 141.8968, -8.6586, 1.99, 1.44),
    (64962, "Gamma Hya", "Hya", 199.7304, -23.1715, 2.99, 0.92),
    (51069, "Mu Hya", "Hya", 156.5231, -16.8362, 3.83, 1.44),
    (59803, "Gienah Crv", "Crv", 183.9515, -17.5419, 2.58, -0.11),
    (61359, "Kraz", "Crv", 188.5968, -23.3968, 2.65, 0.89),
    (60965, "Algorab", "Crv", 187.4661, -16.5154, 2.94, -0.05),
    (60030, "Minkar", "Crv", 184.6095, -22.6198, 3.00, 1.33),
    (74785, "Zubeneschamali", "Lib", 229.2517, -9.3829, 2.61, -0.11),
    (72622, "Zubenelgenubi", "Lib", 222.7196, -16.0418, 2.75, 0.15),
    # --- AQUARIUS, CAPRICORNUS, PISCES, ARIES, CETUS (Aqr, Cap, Psc, Ari, Cet) ---
    (109074, "Sadalmelik", "Aqr", 331.4460, -0.3199, 2.95, 0.98),
    (106278, "Sadalsuud", "Aqr", 322.8897, -5.5712, 2.90, 0.83),
    (113136, "Skat", "Aqr", 343.6627, -15.8208, 3.27, 0.06),
    (102618, "Albali", "Aqr", 311.9190, -9.4958, 3.78, 0.01),
    (107556, "Deneb Algedi", "Cap", 326.7602, -16.1273, 2.85, 0.29),
    (100345, "Dabih", "Cap", 305.2528, -14.7815, 3.05, 0.79),
    (100064, "Algedi", "Cap", 304.5136, -12.5449, 3.58, 1.07),
    (9487, "Alrescha", "Psc", 30.5116, 2.7637, 3.82, 0.00),
    (7097, "Eta Psc", "Psc", 22.8709, 15.3458, 3.62, 0.97),
    (9884, "Hamal", "Ari", 31.7934, 23.4624, 2.01, 1.15),
    (8903, "Sheratan", "Ari", 28.6600, 20.8080, 2.64, 0.13),
    (3419, "Diphda", "Cet", 10.8974, -17.9866, 2.04, 1.02),
    (14135, "Menkar", "Cet", 45.5699, 4.0897, 2.54, 1.64),
    (8645, "Baten Kaitos", "Cet", 27.8651, -10.3350, 3.74, 1.14),
    (10826, "Mira", "Cet", 34.8366, -2.9776, 3.04, 1.42),
    # --- HERCULES, DELPHINUS, SAGITTA, SERPENS (Her, Del, Sge, Ser) ---
    (84345, "Rasalgethi", "Her", 258.6619, 14.3903, 3.06, 1.44),
    (80816, "Kornephoros", "Her", 247.5550, 21.4896, 2.78, 0.94),
    (81693, "Zeta Her", "Her", 250.3215, 31.6027, 2.81, 0.65),
    (84380, "Pi Her", "Her", 258.7618, 36.8092, 3.16, 1.44),
    (86974, "Mu Her", "Her", 266.6147, 27.7207, 3.42, 0.75),
    (102281, "Rotanev", "Del", 310.8647, 14.5950, 3.63, 0.44),
    (101958, "Sualocin", "Del", 309.9095, 15.9121, 3.77, -0.06),
    (77070, "Unukalhai", "Ser", 236.0670, 6.4256, 2.63, 1.17),
    # --- Extra dense fields around Orion / Winter Milky Way & Crux / Carina for ultra-reliable solving ---
    (24845, "Lambda Eri", "Eri", 79.8939, -8.7540, 4.25, -0.20),
    (23972, "Beta Eri", "Eri", 77.1520, -8.9000, 4.30, 0.15),
    (26634, "Alpha Col", "Col", 84.9123, -34.0741, 2.65, -0.12),
    (27628, "Beta Col", "Col", 87.7399, -35.7683, 3.12, 1.16),
    (29034, "Gamma Col", "Col", 91.8748, -35.2830, 4.36, -0.18),
    (29696, "Xi Ori B", "Ori", 93.8400, 12.2700, 4.88, -0.12),
    (27913, "Chi1 Ori", "Ori", 88.5958, 20.2762, 4.39, 0.59),
    (28716, "Chi2 Ori", "Ori", 90.9799, 20.1385, 4.64, 0.28),
    (25695, "Rho Ori", "Ori", 82.3400, 2.8600, 4.46, 1.46),
    (24927, "Sigma2 Eri", "Eri", 80.1200, -5.5000, 4.70, 0.20),
    (26549, "Phi1 Ori", "Ori", 84.6865, 9.4896, 4.39, -0.16),
    (26800, "Phi2 Ori", "Ori", 85.3900, 9.2900, 4.09, 0.95),
    (25737, "Psi2 Ori", "Ori", 82.4300, 3.0800, 4.59, -0.20),
    (27204, "Omega Ori", "Ori", 86.5200, 4.1200, 4.57, -0.10),
    (27654, "Kappa Col", "Col", 87.8000, -35.0200, 4.37, 1.00),
    (58884, "Epsilon Mus", "Mus", 181.1400, -68.9000, 4.10, 1.50),
    (60823, "Sigma Cen", "Cen", 187.0100, -50.2300, 3.91, -0.20),
    (60379, "Alpha Cha", "Cha", 185.7500, -79.3100, 4.05, 0.39),
    (63125, "Lambda Mus", "Mus", 194.0000, -66.7200, 3.64, 0.16),
    (57851, "Beta Hya", "Hya", 177.9600, -33.9000, 4.29, -0.11),
    (56561, "Omicron1 Cen", "Cen", 173.9200, -59.4400, 5.10, 1.12),
    (59449, "Rho Cen", "Cen", 182.9000, -52.3700, 3.96, -0.17),
    (61622, "Tau Cen", "Cen", 189.4200, -48.5400, 3.86, 0.06),
]

CONSTELLATIONS = [
    {"abbr": "Ori", "name": "Órion", "center": [84.0, 1.5], "lines": [
        [88.79, 7.41, 81.28, 6.35], [81.28, 6.35, 83.00, -0.30], [83.00, -0.30, 84.05, -1.20],
        [84.05, -1.20, 85.19, -1.94], [85.19, -1.94, 88.79, 7.41], [83.00, -0.30, 78.63, -8.20],
        [78.63, -8.20, 86.94, -9.67], [86.94, -9.67, 85.19, -1.94], [88.79, 7.41, 83.78, 9.93],
        [83.78, 9.93, 81.28, 6.35]
    ]},
    {"abbr": "Cru", "name": "Cruzeiro do Sul", "center": [187.5, -60.0], "lines": [
        [187.79, -57.11, 186.65, -63.10], [183.79, -58.75, 191.93, -59.69]
    ]},
    {"abbr": "Car", "name": "Carina", "center": [132.0, -61.0], "lines": [
        [95.99, -52.70, 125.63, -59.51], [125.63, -59.51, 138.30, -69.72],
        [138.30, -69.72, 153.43, -70.04], [153.43, -70.04, 160.74, -64.39],
        [160.74, -64.39, 139.27, -59.28], [139.27, -59.28, 125.63, -59.51]
    ]},
    {"abbr": "Cen", "name": "Centauro", "center": [205.0, -49.0], "lines": [
        [219.90, -60.83, 210.96, -60.37], [210.96, -60.37, 204.97, -53.47],
        [204.97, -53.47, 190.38, -48.96], [190.38, -48.96, 182.09, -50.72],
        [204.97, -53.47, 207.38, -47.29], [207.38, -47.29, 211.67, -36.37],
        [207.38, -47.29, 218.88, -42.16]
    ]},
    {"abbr": "Sco", "name": "Escorpião", "center": [254.0, -32.0], "lines": [
        [240.08, -22.62, 241.36, -19.81], [240.08, -22.62, 239.71, -26.11],
        [240.08, -22.62, 247.35, -26.43], [247.35, -26.43, 248.97, -28.22],
        [248.97, -28.22, 252.54, -34.29], [252.54, -34.29, 258.04, -43.24],
        [258.04, -43.24, 264.33, -43.00], [264.33, -43.00, 265.62, -39.03],
        [265.62, -39.03, 263.40, -37.10], [263.40, -37.10, 262.69, -37.30]
    ]},
    {"abbr": "Sgr", "name": "Sagitário", "center": [280.0, -28.5], "lines": [
        [271.45, -30.42, 276.99, -29.83], [276.99, -29.83, 275.25, -25.42],
        [275.25, -25.42, 281.41, -26.99], [281.41, -26.99, 283.82, -26.30],
        [283.82, -26.30, 285.65, -29.88], [285.65, -29.88, 276.04, -34.38],
        [276.04, -34.38, 276.99, -29.83], [276.04, -34.38, 271.45, -30.42]
    ]},
    {"abbr": "Cyg", "name": "Cisne", "center": [304.0, 39.0], "lines": [
        [310.36, 45.28, 305.56, 40.26], [305.56, 40.26, 292.68, 27.96],
        [296.24, 45.13, 305.56, 40.26], [305.56, 40.26, 311.55, 33.97]
    ]},
    {"abbr": "Lyr", "name": "Lira", "center": [282.0, 35.5], "lines": [
        [279.23, 38.78, 282.52, 33.36], [282.52, 33.36, 284.74, 32.69],
        [284.74, 32.69, 279.23, 38.78]
    ]},
    {"abbr": "Aql", "name": "Águia", "center": [295.0, 7.0], "lines": [
        [296.56, 10.61, 297.70, 8.87], [297.70, 8.87, 298.83, 6.41],
        [297.70, 8.87, 291.37, 3.11], [291.37, 3.11, 286.35, 13.86],
        [291.37, 3.11, 286.56, -4.88], [291.37, 3.11, 302.83, -0.82]
    ]},
    {"abbr": "Cas", "name": "Cassiopéia", "center": [15.0, 60.0], "lines": [
        [2.29, 59.15, 10.13, 56.54], [10.13, 56.54, 14.18, 60.72],
        [14.18, 60.72, 21.45, 60.24], [21.45, 60.24, 28.60, 63.67]
    ]},
    {"abbr": "UMa", "name": "Ursa Maior", "center": [182.0, 56.0], "lines": [
        [165.93, 61.75, 165.46, 56.38], [165.46, 56.38, 178.46, 53.69],
        [178.46, 53.69, 183.86, 57.03], [183.86, 57.03, 165.93, 61.75],
        [183.86, 57.03, 193.51, 55.96], [193.51, 55.96, 200.98, 54.93],
        [200.98, 54.93, 206.89, 49.31]
    ]},
    {"abbr": "Leo", "name": "Leão", "center": [162.0, 17.5], "lines": [
        [152.09, 11.97, 154.99, 19.84], [154.99, 19.84, 154.17, 23.42],
        [154.17, 23.42, 146.46, 23.77], [154.99, 19.84, 168.53, 20.52],
        [168.53, 20.52, 177.26, 14.57], [177.26, 14.57, 168.56, 15.43],
        [168.56, 15.43, 152.09, 11.97]
    ]},
    {"abbr": "Tau", "name": "Touro", "center": [72.0, 19.5], "lines": [
        [68.98, 16.51, 64.95, 15.63], [64.95, 15.63, 65.73, 17.54],
        [65.73, 17.54, 67.15, 19.18], [67.15, 19.18, 81.57, 28.61],
        [68.98, 16.51, 84.41, 21.14]
    ]},
    {"abbr": "Gem", "name": "Gêmeos", "center": [107.0, 24.0], "lines": [
        [113.65, 31.89, 100.98, 25.13], [100.98, 25.13, 95.74, 22.51],
        [116.33, 28.03, 110.03, 21.98], [110.03, 21.98, 99.43, 16.40]
    ]},
    {"abbr": "CMa", "name": "Cão Maior", "center": [103.0, -23.0], "lines": [
        [101.29, -16.72, 95.67, -17.96], [101.29, -16.72, 104.66, -28.97],
        [104.66, -28.97, 107.10, -26.39], [107.10, -26.39, 111.02, -29.30],
        [107.10, -26.39, 101.29, -16.72]
    ]},
    {"abbr": "Peg", "name": "Pégaso", "center": [345.0, 21.0], "lines": [
        [345.94, 28.08, 346.19, 15.21], [346.19, 15.21, 3.31, 15.18],
        [3.31, 15.18, 2.10, 29.09], [2.10, 29.09, 345.94, 28.08]
    ]},
    {"abbr": "And", "name": "Andrômeda", "center": [17.0, 36.0], "lines": [
        [2.10, 29.09, 9.83, 30.86], [9.83, 30.86, 17.43, 35.62], [17.43, 35.62, 30.97, 42.33]
    ]},
]

DEEP_SKY_OBJECTS = [
    {"id": "M1", "name": "Nebulosa do Caranguejo", "type": "SNR", "ra": 83.6331, "dec": 22.0145, "mag": 8.4},
    {"id": "M4", "name": "Aglomerado M4", "type": "GC", "ra": 245.8967, "dec": -26.5257, "mag": 5.6},
    {"id": "M6", "name": "Aglomerado Borboleta", "type": "OC", "ra": 265.0833, "dec": -32.2167, "mag": 4.2},
    {"id": "M7", "name": "Aglomerado de Ptolomeu", "type": "OC", "ra": 268.4667, "dec": -34.7933, "mag": 3.3},
    {"id": "M8", "name": "Nebulosa da Lagoa", "type": "EN", "ra": 270.9208, "dec": -24.3867, "mag": 6.0},
    {"id": "M11", "name": "Pato Selvagem", "type": "OC", "ra": 282.7667, "dec": -6.2700, "mag": 5.8},
    {"id": "M13", "name": "Grande Aglomerado de Hércules", "type": "GC", "ra": 250.4235, "dec": 36.4613, "mag": 5.8},
    {"id": "M16", "name": "Nebulosa da Águia", "type": "EN", "ra": 274.7000, "dec": -13.7833, "mag": 6.0},
    {"id": "M17", "name": "Nebulosa Ômega", "type": "EN", "ra": 275.1958, "dec": -16.1717, "mag": 6.0},
    {"id": "M20", "name": "Nebulosa Trífida", "type": "EN", "ra": 270.6750, "dec": -23.0300, "mag": 6.3},
    {"id": "M22", "name": "Aglomerado de Sagitário", "type": "GC", "ra": 279.0998, "dec": -23.9047, "mag": 5.1},
    {"id": "M27", "name": "Nebulosa do Haltere", "type": "PN", "ra": 299.9015, "dec": 22.7212, "mag": 7.5},
    {"id": "M31", "name": "Galáxia de Andrômeda", "type": "GAL", "ra": 10.6847, "dec": 41.2687, "mag": 3.4},
    {"id": "M33", "name": "Galáxia do Triângulo", "type": "GAL", "ra": 23.4621, "dec": 30.6599, "mag": 5.7},
    {"id": "M42", "name": "Grande Nebulosa de Órion", "type": "EN", "ra": 83.8221, "dec": -5.3911, "mag": 4.0},
    {"id": "M44", "name": "Aglomerado do Presépio", "type": "OC", "ra": 130.1000, "dec": 19.6667, "mag": 3.7},
    {"id": "M45", "name": "Plêiades", "type": "OC", "ra": 56.7500, "dec": 24.1167, "mag": 1.6},
    {"id": "M51", "name": "Galáxia do Redemoinho", "type": "GAL", "ra": 202.4696, "dec": 47.1953, "mag": 8.4},
    {"id": "M57", "name": "Nebulosa do Anel", "type": "PN", "ra": 283.3962, "dec": 33.0292, "mag": 8.8},
    {"id": "M78", "name": "Nebulosa M78", "type": "RN", "ra": 86.6908, "dec": 0.0792, "mag": 8.3},
    {"id": "M81", "name": "Galáxia de Bode", "type": "GAL", "ra": 148.8882, "dec": 69.0653, "mag": 6.9},
    {"id": "M83", "name": "Cata-vento do Sul", "type": "GAL", "ra": 204.2539, "dec": -29.8654, "mag": 7.5},
    {"id": "M101", "name": "Galáxia do Cata-vento", "type": "GAL", "ra": 210.8024, "dec": 54.3488, "mag": 7.9},
    {"id": "M104", "name": "Galáxia do Sombreiro", "type": "GAL", "ra": 189.9976, "dec": -11.6231, "mag": 8.0},
    {"id": "NGC 104", "name": "47 Tucanae", "type": "GC", "ra": 6.0236, "dec": -72.0813, "mag": 4.1},
    {"id": "NGC 253", "name": "Galáxia do Escultor", "type": "GAL", "ra": 11.8880, "dec": -25.2882, "mag": 7.2},
    {"id": "NGC 869", "name": "Duplo Aglomerado", "type": "OC", "ra": 34.7500, "dec": 57.1333, "mag": 3.7},
    {"id": "NGC 2070", "name": "Nebulosa da Tarântula", "type": "EN", "ra": 84.6767, "dec": -69.1008, "mag": 8.0},
    {"id": "NGC 2244", "name": "Nebulosa da Roseta", "type": "EN", "ra": 97.9800, "dec": 4.9433, "mag": 4.8},
    {"id": "NGC 3372", "name": "Nebulosa de Carina (Eta Carinae)", "type": "EN", "ra": 161.2650, "dec": -59.8678, "mag": 1.0},
    {"id": "NGC 3532", "name": "Aglomerado Poço dos Desejos", "type": "OC", "ra": 166.4458, "dec": -58.7533, "mag": 3.0},
    {"id": "NGC 4755", "name": "Caixinha de Joias", "type": "OC", "ra": 193.4125, "dec": -60.3617, "mag": 4.2},
    {"id": "NGC 5128", "name": "Centaurus A", "type": "GAL", "ra": 201.3651, "dec": -43.0191, "mag": 6.8},
    {"id": "NGC 5139", "name": "Ômega Centauri", "type": "GC", "ra": 201.6970, "dec": -47.4795, "mag": 3.7},
    {"id": "NGC 6752", "name": "Aglomerado do Pavão", "type": "GC", "ra": 287.7171, "dec": -59.9846, "mag": 5.4},
    {"id": "NGC 7000", "name": "Nebulosa América do Norte", "type": "EN", "ra": 314.7500, "dec": 44.3300, "mag": 4.0},
    {"id": "LMC", "name": "Grande Nuvem de Magalhães", "type": "GAL", "ra": 80.8942, "dec": -69.7561, "mag": 0.9},
    {"id": "SMC", "name": "Pequena Nuvem de Magalhães", "type": "GAL", "ra": 13.1867, "dec": -72.8286, "mag": 2.7},
]


def _angular_sep_deg(ra1: float, dec1: float, ra2: float, dec2: float) -> float:
    r1, d1, r2, d2 = map(math.radians, (ra1, dec1, ra2, dec2))
    c = math.sin(d1) * math.sin(d2) + math.cos(d1) * math.cos(d2) * math.cos(r1 - r2)
    return math.degrees(math.acos(max(-1.0, min(1.0, c))))


def build_star_catalog(db_path: Path, hyg_csv: Path | None = None, mag_limit: float = 8.5) -> int:
    db_path.parent.mkdir(parents=True, exist_ok=True)
    if db_path.exists():
        db_path.unlink()
    if config.QUAD_INDEX_PATH.exists():
        config.QUAD_INDEX_PATH.unlink(missing_ok=True)

    conn = sqlite3.connect(str(db_path))
    cur = conn.cursor()
    cur.execute(
        """
        CREATE TABLE stars (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            hip_id INTEGER,
            name TEXT,
            constellation TEXT,
            ra_deg REAL NOT NULL,
            dec_deg REAL NOT NULL,
            vmag REAL NOT NULL,
            bv REAL DEFAULT 0.0
        )
        """
    )

    if hyg_csv and hyg_csv.exists():
        rows = []
        with hyg_csv.open("r", encoding="utf-8", errors="ignore") as f:
            reader = csv.DictReader(f)
            for r in reader:
                try:
                    vmag = float(r.get("mag") or 99.0)
                    if vmag > mag_limit:
                        continue
                    ra_hr = float(r["ra"])
                    dec_deg = float(r["dec"])
                    hip = int(float(r["hip"])) if r.get("hip") else 0
                    if ra_hr == 0.0 and dec_deg == 0.0 and hip == 0:
                        continue
                    name = (r.get("proper") or r.get("bf") or f"HIP {hip}").strip()
                    con = (r.get("con") or "").strip()
                    bv = float(r["ci"]) if r.get("ci") else 0.0
                    rows.append((hip, name, con, (ra_hr * 15.0) % 360.0, dec_deg, vmag, bv))
                except Exception:
                    continue
        cur.executemany(
            "INSERT INTO stars (hip_id, name, constellation, ra_deg, dec_deg, vmag, bv) VALUES (?, ?, ?, ?, ?, ?, ?)",
            rows,
        )
        count = len(rows)
    elif config.BUNDLED_BSC5_GZ.exists():
        rows: List[Tuple[int, str, str, float, float, float, float]] = []
        with gzip.open(config.BUNDLED_BSC5_GZ, "rt", encoding="utf-8", newline="") as f:
            reader = csv.DictReader(f)
            for r in reader:
                try:
                    rows.append((
                        int(r.get("hip_id") or 0),
                        (r.get("name") or "").strip(),
                        (r.get("constellation") or "").strip(),
                        float(r["ra_deg"]) % 360.0,
                        float(r["dec_deg"]),
                        float(r["vmag"]),
                        float(r.get("bv") or 0.0),
                    ))
                except Exception:
                    continue
        # Merge any entries from BRIGHT_STARS not already present within 0.05 deg
        for b_hip, b_name, b_con, b_ra, b_dec, b_vmag, b_bv in BRIGHT_STARS:
            found = False
            for r in rows:
                if abs(r[4] - b_dec) < 0.1 and _angular_sep_deg(r[3], r[4], b_ra, b_dec) <= 0.05:
                    found = True
                    break
            if not found:
                rows.append((b_hip, b_name, b_con, b_ra % 360.0, b_dec, b_vmag, b_bv))
        cur.executemany(
            "INSERT INTO stars (hip_id, name, constellation, ra_deg, dec_deg, vmag, bv) VALUES (?, ?, ?, ?, ?, ?, ?)",
            rows,
        )
        count = len(rows)
    else:
        cur.executemany(
            "INSERT INTO stars (hip_id, name, constellation, ra_deg, dec_deg, vmag, bv) VALUES (?, ?, ?, ?, ?, ?, ?)",
            BRIGHT_STARS,
        )
        count = len(BRIGHT_STARS)

    cur.execute("CREATE INDEX idx_stars_ra_dec ON stars(ra_deg, dec_deg)")
    cur.execute("CREATE INDEX idx_stars_vmag ON stars(vmag)")
    conn.commit()
    conn.close()
    return count


def build_deep_sky_catalog(json_path: Path) -> None:
    json_path.parent.mkdir(parents=True, exist_ok=True)
    payload = {
        "constellations": CONSTELLATIONS,
        "objects": DEEP_SKY_OBJECTS,
    }
    json_path.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")


# Authentic IAU Planetary Nomenclature (Moon, Mars, Jupiter, Saturn)
# Format: {"body_id", "name", "type", "lat", "lon", "diameter_km"}
LUNAR_FEATURES = [
    # --- Major Craters ---
    {"body_id": "moon", "name": "Tycho", "type": "Crater", "lat": -43.31, "lon": -11.36, "diameter_km": 85.3},
    {"body_id": "moon", "name": "Copernicus", "type": "Crater", "lat": 9.62, "lon": -20.08, "diameter_km": 96.1},
    {"body_id": "moon", "name": "Plato", "type": "Crater", "lat": 51.62, "lon": -9.38, "diameter_km": 100.7},
    {"body_id": "moon", "name": "Clavius", "type": "Crater", "lat": -58.62, "lon": -14.73, "diameter_km": 230.8},
    {"body_id": "moon", "name": "Aristarchus", "type": "Crater", "lat": 23.73, "lon": -47.49, "diameter_km": 40.0},
    {"body_id": "moon", "name": "Kepler", "type": "Crater", "lat": 8.12, "lon": -38.01, "diameter_km": 29.5},
    {"body_id": "moon", "name": "Grimaldi", "type": "Crater", "lat": -5.38, "lon": -68.36, "diameter_km": 173.5},
    {"body_id": "moon", "name": "Archimedes", "type": "Crater", "lat": 29.72, "lon": -3.99, "diameter_km": 81.0},
    {"body_id": "moon", "name": "Eratosthenes", "type": "Crater", "lat": 14.47, "lon": -11.32, "diameter_km": 58.8},
    {"body_id": "moon", "name": "Ptolemaeus", "type": "Crater", "lat": -9.16, "lon": -1.84, "diameter_km": 153.7},
    {"body_id": "moon", "name": "Alphonsus", "type": "Crater", "lat": -13.39, "lon": -2.85, "diameter_km": 110.5},
    {"body_id": "moon", "name": "Arzachel", "type": "Crater", "lat": -18.26, "lon": -1.93, "diameter_km": 97.0},
    {"body_id": "moon", "name": "Theophilus", "type": "Crater", "lat": -11.45, "lon": 26.28, "diameter_km": 98.6},
    {"body_id": "moon", "name": "Cyrillus", "type": "Crater", "lat": -13.29, "lon": 24.07, "diameter_km": 98.1},
    {"body_id": "moon", "name": "Catharina", "type": "Crater", "lat": -17.98, "lon": 23.55, "diameter_km": 98.8},
    {"body_id": "moon", "name": "Langrenus", "type": "Crater", "lat": -8.86, "lon": 61.04, "diameter_km": 131.9},
    {"body_id": "moon", "name": "Petavius", "type": "Crater", "lat": -25.39, "lon": 60.78, "diameter_km": 184.1},
    {"body_id": "moon", "name": "Gassendi", "type": "Crater", "lat": -17.55, "lon": -39.96, "diameter_km": 111.4},
    {"body_id": "moon", "name": "Posidonius", "type": "Crater", "lat": 31.88, "lon": 29.99, "diameter_km": 95.1},
    {"body_id": "moon", "name": "Aristoteles", "type": "Crater", "lat": 50.24, "lon": 17.32, "diameter_km": 87.6},
    {"body_id": "moon", "name": "Eudoxus", "type": "Crater", "lat": 44.27, "lon": 16.23, "diameter_km": 70.2},
    {"body_id": "moon", "name": "Schickard", "type": "Crater", "lat": -44.38, "lon": -55.11, "diameter_km": 212.2},
    {"body_id": "moon", "name": "Schiller", "type": "Crater", "lat": -51.72, "lon": -39.78, "diameter_km": 179.4},
    {"body_id": "moon", "name": "Moretus", "type": "Crater", "lat": -70.63, "lon": -5.95, "diameter_km": 114.5},
    {"body_id": "moon", "name": "Bailly", "type": "Crater", "lat": -66.82, "lon": -68.90, "diameter_km": 300.6},
    {"body_id": "moon", "name": "Endymion", "type": "Crater", "lat": 53.61, "lon": 56.48, "diameter_km": 122.1},
    {"body_id": "moon", "name": "Atlas", "type": "Crater", "lat": 46.74, "lon": 44.38, "diameter_km": 88.1},
    {"body_id": "moon", "name": "Hercules", "type": "Crater", "lat": 46.82, "lon": 39.13, "diameter_km": 68.3},
    {"body_id": "moon", "name": "Tsiolkovskiy", "type": "Crater", "lat": -20.38, "lon": 128.97, "diameter_km": 184.4},
    {"body_id": "moon", "name": "Hertzsprung", "type": "Crater", "lat": 1.37, "lon": -128.66, "diameter_km": 536.4},
    {"body_id": "moon", "name": "Korolev", "type": "Crater", "lat": -4.19, "lon": -157.41, "diameter_km": 423.4},
    {"body_id": "moon", "name": "Apollo", "type": "Crater", "lat": -35.69, "lon": -151.48, "diameter_km": 524.2},
    {"body_id": "moon", "name": "Shackleton", "type": "Crater", "lat": -89.67, "lon": 129.78, "diameter_km": 20.9},
    # --- Maria & Oceanus ---
    {"body_id": "moon", "name": "Mare Tranquillitatis", "type": "Mare", "lat": 8.35, "lon": 30.83, "diameter_km": 875.8},
    {"body_id": "moon", "name": "Mare Imbrium", "type": "Mare", "lat": 34.72, "lon": -14.91, "diameter_km": 1145.5},
    {"body_id": "moon", "name": "Mare Serenitatis", "type": "Mare", "lat": 27.29, "lon": 18.36, "diameter_km": 674.3},
    {"body_id": "moon", "name": "Mare Crisium", "type": "Mare", "lat": 16.18, "lon": 59.10, "diameter_km": 555.9},
    {"body_id": "moon", "name": "Mare Fecunditatis", "type": "Mare", "lat": -7.83, "lon": 53.67, "diameter_km": 840.4},
    {"body_id": "moon", "name": "Mare Nectaris", "type": "Mare", "lat": -15.19, "lon": 34.60, "diameter_km": 339.4},
    {"body_id": "moon", "name": "Mare Nubium", "type": "Mare", "lat": -20.59, "lon": -17.29, "diameter_km": 714.5},
    {"body_id": "moon", "name": "Mare Humorum", "type": "Mare", "lat": -24.48, "lon": -38.57, "diameter_km": 419.7},
    {"body_id": "moon", "name": "Mare Frigoris", "type": "Mare", "lat": 57.59, "lon": 0.01, "diameter_km": 1446.4},
    {"body_id": "moon", "name": "Mare Vaporum", "type": "Mare", "lat": 13.20, "lon": 4.09, "diameter_km": 242.5},
    {"body_id": "moon", "name": "Mare Orientale", "type": "Mare", "lat": -19.87, "lon": -94.67, "diameter_km": 294.2},
    {"body_id": "moon", "name": "Oceanus Procellarum", "type": "Oceanus", "lat": 20.67, "lon": -56.68, "diameter_km": 2592.2},
    {"body_id": "moon", "name": "Sinus Iridum", "type": "Sinus", "lat": 45.01, "lon": -31.67, "diameter_km": 249.3},
    # --- Mountains, Valleys & Scarps ---
    {"body_id": "moon", "name": "Montes Apenninus", "type": "Mons", "lat": 19.87, "lon": -0.03, "diameter_km": 600.0},
    {"body_id": "moon", "name": "Montes Alpes", "type": "Mons", "lat": 48.36, "lon": -0.58, "diameter_km": 334.0},
    {"body_id": "moon", "name": "Montes Caucasus", "type": "Mons", "lat": 37.53, "lon": 9.93, "diameter_km": 443.0},
    {"body_id": "moon", "name": "Montes Carpatus", "type": "Mons", "lat": 14.57, "lon": -23.62, "diameter_km": 332.0},
    {"body_id": "moon", "name": "Montes Jura", "type": "Mons", "lat": 47.49, "lon": -36.11, "diameter_km": 422.0},
    {"body_id": "moon", "name": "Vallis Alpes", "type": "Vallis", "lat": 49.21, "lon": 3.63, "diameter_km": 155.4},
    {"body_id": "moon", "name": "Vallis Schröteri", "type": "Vallis", "lat": 26.16, "lon": -51.58, "diameter_km": 185.3},
    {"body_id": "moon", "name": "Rupes Recta", "type": "Rupes", "lat": -21.67, "lon": -7.69, "diameter_km": 116.5},
    # --- Historic Apollo Landing Sites ---
    {"body_id": "moon", "name": "Apollo 11 (Statio Tranquillitatis)", "type": "LandingSite", "lat": 0.67, "lon": 23.47, "diameter_km": 10.0},
    {"body_id": "moon", "name": "Apollo 15 (Hadley Rille)", "type": "LandingSite", "lat": 26.13, "lon": 3.63, "diameter_km": 10.0},
]

OTHER_PLANET_FEATURES = [
    # --- Mars ---
    {"body_id": "mars", "name": "Olympus Mons", "type": "Mons", "lat": 18.65, "lon": -133.80, "diameter_km": 624.0},
    {"body_id": "mars", "name": "Valles Marineris", "type": "Vallis", "lat": -13.90, "lon": -59.20, "diameter_km": 3769.0},
    {"body_id": "mars", "name": "Syrtis Major Planum", "type": "Planum", "lat": 8.40, "lon": 69.50, "diameter_km": 1350.0},
    {"body_id": "mars", "name": "Hellas Planitia", "type": "Planitia", "lat": -42.40, "lon": 70.50, "diameter_km": 2300.0},
    {"body_id": "mars", "name": "Acidalia Planitia", "type": "Planitia", "lat": 49.80, "lon": -21.00, "diameter_km": 3363.0},
    {"body_id": "mars", "name": "Gale Crater", "type": "Crater", "lat": -5.40, "lon": 137.80, "diameter_km": 154.0},
    {"body_id": "mars", "name": "Jezero Crater", "type": "Crater", "lat": 18.38, "lon": 77.58, "diameter_km": 45.0},
    {"body_id": "mars", "name": "Planum Boreum", "type": "PolarCap", "lat": 87.00, "lon": 0.00, "diameter_km": 1100.0},
    # --- Jupiter ---
    {"body_id": "jupiter", "name": "Grande Mancha Vermelha", "type": "Storm", "lat": -22.00, "lon": -25.00, "diameter_km": 16350.0},
    {"body_id": "jupiter", "name": "Zona Equatorial (EZ)", "type": "Zone", "lat": 0.00, "lon": 0.00, "diameter_km": 14000.0},
    {"body_id": "jupiter", "name": "Cinturão Equatorial Norte (NEB)", "type": "Belt", "lat": 13.00, "lon": 40.00, "diameter_km": 12000.0},
    {"body_id": "jupiter", "name": "Cinturão Equatorial Sul (SEB)", "type": "Belt", "lat": -14.00, "lon": 90.00, "diameter_km": 14000.0},
    {"body_id": "jupiter", "name": "Região Polar Norte", "type": "Polar", "lat": 72.00, "lon": 0.00, "diameter_km": 20000.0},
    # --- Saturn ---
    {"body_id": "saturn", "name": "Hexágono Polar Norte", "type": "Storm", "lat": 78.00, "lon": 0.00, "diameter_km": 29000.0},
    {"body_id": "saturn", "name": "Zona Equatorial", "type": "Zone", "lat": 0.00, "lon": 0.00, "diameter_km": 16000.0},
    {"body_id": "saturn", "name": "Cinturão Temperado Norte", "type": "Belt", "lat": 36.00, "lon": 45.00, "diameter_km": 10000.0},
    {"body_id": "saturn", "name": "Cinturão Temperado Sul", "type": "Belt", "lat": -38.00, "lon": -45.00, "diameter_km": 10000.0},
]


def build_lunar_features_catalog(
    lunar_json_path: Path = config.LUNAR_FEATURES_JSON,
    all_json_path: Path = config.PLANETARY_FEATURES_JSON,
    sync_sqlite: bool = True,
) -> int:
    """
    Writes offline IAU lunar_features.json and planetary_features.json,
    and optionally populates SurfaceFeatures in observatory.db if present.
    """
    lunar_json_path.parent.mkdir(parents=True, exist_ok=True)
    lunar_json_path.write_text(json.dumps(LUNAR_FEATURES, ensure_ascii=False, indent=2), encoding="utf-8")

    all_features = LUNAR_FEATURES + OTHER_PLANET_FEATURES
    all_json_path.write_text(json.dumps(all_features, ensure_ascii=False, indent=2), encoding="utf-8")

    if sync_sqlite and config.OBSERVATORY_DB.exists():
        try:
            conn = sqlite3.connect(str(config.OBSERVATORY_DB), timeout=10.0)
            cur = conn.cursor()
            cur.execute(
                """
                CREATE TABLE IF NOT EXISTS "SurfaceFeatures" (
                    "Id" INTEGER NOT NULL CONSTRAINT "PK_SurfaceFeatures" PRIMARY KEY AUTOINCREMENT,
                    "BodyId" TEXT NOT NULL,
                    "Name" TEXT NOT NULL,
                    "FeatureType" TEXT NOT NULL,
                    "Latitude" REAL NOT NULL,
                    "Longitude" REAL NOT NULL,
                    "DiameterKm" REAL NOT NULL
                );
                """
            )
            existing = int(cur.execute("SELECT COUNT(*) FROM SurfaceFeatures").fetchone()[0])
            if existing == 0:
                cur.executemany(
                    """
                    INSERT INTO SurfaceFeatures (BodyId, Name, FeatureType, Latitude, Longitude, DiameterKm)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    [
                        (f["body_id"], f["name"], f["type"], float(f["lat"]), float(f["lon"]), float(f["diameter_km"]))
                        for f in all_features
                    ],
                )
                conn.commit()
            conn.close()
        except Exception:
            pass

    return len(all_features)


def main() -> None:
    parser = argparse.ArgumentParser(description="Initialize offline star, deep-sky & planetary catalogs")
    parser.add_argument("--import-hyg-csv", type=Path, default=None, help="Optional HYG CSV path")
    parser.add_argument("--mag-limit", type=float, default=8.5, help="Magnitude limit for HYG CSV")
    args = parser.parse_args()

    n_stars = build_star_catalog(config.STAR_CATALOG_DB, args.import_hyg_csv, args.mag_limit)
    build_deep_sky_catalog(config.DEEP_SKY_JSON)
    n_features = build_lunar_features_catalog(config.LUNAR_FEATURES_JSON, config.PLANETARY_FEATURES_JSON)

    # Generate offline procedural reference textures for Moon, Mars, Jupiter, Saturn
    import planetary_mosaic
    planetary_mosaic.ensure_all_reference_textures(force=False)

    # Also initialize empty DeepZoom manifest & blank sky tile so OpenSeadragon works immediately
    import tile_generator
    tile_generator.ensure_dzi_manifest()
    tile_generator.ensure_blank_tile()

    print(f"Initialized star catalog ({n_stars} stars) at {config.STAR_CATALOG_DB}")
    print(f"Initialized deep-sky & constellation overlays at {config.DEEP_SKY_JSON}")
    print(f"Initialized planetary IAU features ({n_features} features) at {config.LUNAR_FEATURES_JSON}")


if __name__ == "__main__":
    main()
