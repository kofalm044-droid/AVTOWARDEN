private static JsonArray scanChests(Object level, double px, double py, double pz) {
        JsonArray arr = new JsonArray();
        try {
            Method getChunkMethod = null;
            for (Method m : level.getClass().getMethods()) {
                if (m.getParameterCount() == 2 && m.getName().equals("getChunk")) {
                    getChunkMethod = m;
                    break;
                }
            }
            if (getChunkMethod == null) return arr;

            int minCx = (int) Math.floor((px - CHEST_RADIUS_XZ) / 16.0);
            int maxCx = (int) Math.floor((px + CHEST_RADIUS_XZ) / 16.0);
            int minCz = (int) Math.floor((pz - CHEST_RADIUS_XZ) / 16.0);
            int maxCz = (int) Math.floor((pz + CHEST_RADIUS_XZ) / 16.0);

            for (int cx = minCx; cx <= maxCx; cx++) {
                for (int cz = minCz; cz <= maxCz; cz++) {
                    Object chunk = getChunkMethod.invoke(level, cx, cz);
                    if (chunk == null) continue;
                    collectBlockEntitiesFromChunk(chunk, px, py, pz, arr);
                }
            }
        } catch (Exception ignored) {
        }
        return arr;
    }

    private static void collectBlockEntitiesFromChunk(Object chunk, double px, double py, double pz, JsonArray arr) {
        try {
            // 1) Пробуем getBlockEntities() -> Map<?, ?>
            for (String mName : new String[]{"getBlockEntities", "getBlockEntitiesMap"}) {
                try {
                    Method m = chunk.getClass().getMethod(mName);
                    Object res = m.invoke(chunk);
                    if (res instanceof java.util.Map<?, ?> map) {
                        for (var entry : map.entrySet()) {
                            addChestIfMatch(entry.getKey(), entry.getValue(), px, py, pz, arr);
                        }
                        return;
                    }
                } catch (NoSuchMethodException ignored) {
                }
            }

            // 2) Запасной путь через getBlockEntitiesPos()
            Method getPositions = chunk.getClass().getMethod("getBlockEntitiesPos");
            Object posSetObj = getPositions.invoke(chunk);
            if (!(posSetObj instanceof Collection<?> positions) || positions.isEmpty()) return;

            Object firstPos = positions.iterator().next();
            Method getBE = chunk.getClass().getMethod("getBlockEntity", firstPos.getClass());
            for (Object pos : positions) {
                if (pos == null) continue;
                Object be = getBE.invoke(chunk, pos);
                addChestIfMatch(pos, be, px, py, pz, arr);
            }
        } catch (Exception ignored) {
        }
    }

    private static void addChestIfMatch(Object pos, Object be, double px, double py, double pz, JsonArray arr) {
        if (pos == null || be == null) return;
        try {
            String clsName = be.getClass().getSimpleName().toLowerCase();
            if (!clsName.contains("chest")) return;

            double bx = ((Number) pos.getClass().getMethod("getX").invoke(pos)).doubleValue() + 0.5;
            double by = ((Number) pos.getClass().getMethod("getY").invoke(pos)).doubleValue();
            double bz = ((Number) pos.getClass().getMethod("getZ").invoke(pos)).doubleValue() + 0.5;

            if (Math.abs(bx - px) <= CHEST_RADIUS_XZ
                    && Math.abs(bz - pz) <= CHEST_RADIUS_XZ
                    && Math.abs(by - py) <= CHEST_RADIUS_Y) {
                JsonObject c = new JsonObject();
                c.addProperty("x", bx);
                c.addProperty("y", by);
                c.addProperty("z", bz);
                arr.add(c);
            }
        } catch (Exception ignored) {
        }
    }
