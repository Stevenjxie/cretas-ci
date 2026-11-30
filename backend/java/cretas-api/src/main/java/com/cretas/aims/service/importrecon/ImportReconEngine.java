package com.cretas.aims.service.importrecon;

import org.apache.poi.ss.usermodel.DateUtil;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.function.BiFunction;

final class ImportReconEngine {
    static final int MAX_DIFFERENCES = 100;
    static final int MAX_ROWS_PER_SHEET = 10_000;
    static final int MAX_ROWS_PER_RUN = 100_000;
    private static final BigDecimal MAX_QUANTITY = new BigDecimal("1000000000");

    enum Role { OUTPUT_BY_DAY, OUTPUT_BY_LOT }
    enum Unit { BOX, KG }
    enum Reason { NO_MATCHING_SOURCE, MISSING_SOURCE, INCOMPLETE_SOURCE, DUPLICATE_SOURCE, UNIT_UNAVAILABLE, INPUT_LIMIT,
        UNVERIFIED_UPLOAD, MISSING_RECORDED_OUTPUT }

    record Profile(Role role, String dateColumn, String codeColumn, String lotColumn, String quantityColumn, Unit unit) {}
    record Sheet(String name, String signature, int expectedRows, List<Long> readings, List<Long> observed) {}
    record Workbook(String hash, String name, List<Sheet> sheets) {}
    record Row(int index, String date, String code, String lot, String quantity) {}
    record Unchecked(LocalDate date, Role source, Reason reason, String sourceName, String code, String batch) {
        Unchecked(LocalDate date, Role source, Reason reason) {
            this(date, source, reason, null, null, null);
        }
    }
    record Key(LocalDate date, String code, String batch) {
        Key(LocalDate date, String code) {
            this(date, code, null);
        }
    }
    record Side(String file, List<String> sheets, List<String> lots, BigDecimal quantity) {}
    record Difference(LocalDate date, String code, Unit unit, Side day, Side lot, BigDecimal difference,
                      String batch, boolean recorded) {
        Difference(LocalDate date, String code, Unit unit, Side day, Side lot, BigDecimal difference) {
            this(date, code, unit, day, lot, difference, null, false);
        }
    }
    record SavedOutput(LocalDate date, String code, String batch, BigDecimal quantity, Unit unit) {}
    record RecordedScope(LocalDate from, LocalDate to, String daySource, String batchSource, Long uploadId,
                         Profile uploadProfile) {
        String name(Role role) {
            return role == Role.OUTPUT_BY_DAY ? daySource : batchSource;
        }
    }
    record RecordedResult(int checkedDays, int checkedBatches, int found, List<Unchecked> unchecked,
                          List<Difference> differences) {
        static RecordedResult unchecked(Reason reason) {
            return new RecordedResult(0, 0, 0, List.of(new Unchecked(null, null, reason)), List.of());
        }

        String status() {
            if (checkedDays == 0 && checkedBatches == 0) return "NOT_MEASURED";
            return unchecked.isEmpty() ? "MEASURED" : "PARTIAL";
        }
    }
    record Result(int checkedDays, int found, List<Unchecked> unchecked, List<Difference> differences, Set<Key> matched) {
        static Result unchecked(Reason reason) {
            return new Result(0, 0, List.of(new Unchecked(null, null, reason)), List.of(), Set.of());
        }

        String status() {
            if (checkedDays == 0) return "NOT_MEASURED";
            return unchecked.isEmpty() ? "MEASURED" : "PARTIAL";
        }
    }

    private static final class Total {
        final Set<String> sheets = new TreeSet<>();
        final Set<String> lots = new TreeSet<>();
        BigDecimal quantity = BigDecimal.ZERO;
        Unit unit;
        boolean mixedUnits;

        void add(String sheet, String lot, BigDecimal value, Unit rowUnit) {
            if (sheet != null) sheets.add(sheet);
            if (lot != null && lots.size() < 50) lots.add(lot);
            quantity = quantity.add(value);
            if (unit != null && unit != rowUnit) mixedUnits = true;
            unit = rowUnit;
        }

        Side side(String file, BigDecimal converted) {
            return new Side(file, List.copyOf(sheets), List.copyOf(lots), converted);
        }
    }

    private static final class SourceFile {
        final Workbook workbook;
        final Map<LocalDate, Map<String, Total>> days = new HashMap<>();
        final Map<LocalDate, Map<Key, Total>> batches = new HashMap<>();
        final Set<LocalDate> incomplete = new HashSet<>();
        boolean unknownDate;

        SourceFile(Workbook workbook) {
            this.workbook = workbook;
        }

        void markIncomplete(LocalDate date) {
            if (date == null) unknownDate = true;
            else incomplete.add(date);
        }
    }

    static Result compare(List<Workbook> books, Map<String, Profile> profiles, Map<String, BigDecimal> kgPerBox,
                          ImportReconTolerance policy,
                          BiFunction<Sheet, Profile, List<Row>> load) {
        var sources = sources(books, profiles, load, false);
        if (sources == null) return Result.unchecked(Reason.INPUT_LIMIT);
        if (sources.values().stream().allMatch(List::isEmpty)) return Result.unchecked(Reason.NO_MATCHING_SOURCE);
        Set<LocalDate> dates = sourceDates(sources);
        if (dates.isEmpty()) return Result.unchecked(Reason.INCOMPLETE_SOURCE);

        return compareWorkbooks(sources, dates, kgPerBox, policy);
    }

    private static Set<LocalDate> sourceDates(Map<Role, List<SourceFile>> sources) {
        Set<LocalDate> dates = new TreeSet<>();
        sources.values().forEach(files -> files.forEach(file -> {
            dates.addAll(file.days.keySet());
            dates.addAll(file.incomplete);
        }));
        return dates;
    }

    private static Map<Role, List<SourceFile>> sources(List<Workbook> books, Map<String, Profile> profiles,
                                                       BiFunction<Sheet, Profile, List<Row>> load, boolean batches) {
        EnumMap<Role, List<SourceFile>> sources = new EnumMap<>(Role.class);
        for (Role role : Role.values()) sources.put(role, new ArrayList<>());
        int rowBudget = MAX_ROWS_PER_RUN;
        for (Workbook book : books) {
            EnumMap<Role, SourceFile> fileSources = new EnumMap<>(Role.class);
            for (Sheet sheet : book.sheets()) {
                Profile profile = profiles.get(sheet.signature());
                if (profile != null) fileSources.computeIfAbsent(profile.role(), ignored -> new SourceFile(book));
            }
            for (Sheet sheet : book.sheets()) {
                Profile profile = profiles.get(sheet.signature());
                if (profile == null) {
                    // An unrecognised sibling can contain the missing part of any recognised source in this file.
                    fileSources.values().forEach(source -> source.markIncomplete(date(sheet.name())));
                    continue;
                }
                SourceFile source = fileSources.get(profile.role());
                List<Row> rows = List.of();
                if (!sheet.readings().isEmpty() && sheet.expectedRows() > 0
                        && sheet.expectedRows() <= MAX_ROWS_PER_SHEET) {
                    rowBudget -= sheet.expectedRows();
                    if (rowBudget < 0) return null;
                    rows = load.apply(sheet, profile);
                }
                readSheet(sheet, profile, source, rows, batches);
            }
            fileSources.forEach((role, file) -> sources.get(role).add(file));
        }
        return sources;
    }

    private static Result compareWorkbooks(Map<Role, List<SourceFile>> sources, Set<LocalDate> dates,
                                           Map<String, BigDecimal> kgPerBox, ImportReconTolerance policy) {
        List<Difference> differences = new ArrayList<>();
        List<Unchecked> unchecked = new ArrayList<>();
        Set<Key> matched = new HashSet<>();
        int checked = 0;
        int found = 0;
        for (LocalDate date : dates) {
            SourceFile day = completeFile(sources.get(Role.OUTPUT_BY_DAY), date, Role.OUTPUT_BY_DAY, unchecked);
            SourceFile lot = completeFile(sources.get(Role.OUTPUT_BY_LOT), date, Role.OUTPUT_BY_LOT, unchecked);
            if (day == null || lot == null) continue;
            if (day.workbook.hash().equals(lot.workbook.hash())) {
                unchecked.add(new Unchecked(date, null, Reason.DUPLICATE_SOURCE));
                continue;
            }
            Map<String, Total> dayTotals = day.days.get(date);
            Map<String, Total> lotTotals = lot.days.get(date);
            Set<String> codes = new TreeSet<>(dayTotals.keySet());
            codes.addAll(lotTotals.keySet());
            Unit dayUnit = commonUnit(dayTotals);
            Unit lotUnit = commonUnit(lotTotals);
            boolean unitsComplete = true;
            Set<Key> equal = new HashSet<>();
            List<Difference> dayDifferences = new ArrayList<>();
            int foundToday = 0;
            for (String code : codes) {
                Total a = dayTotals.get(code);
                Total b = lotTotals.get(code);
                Unit leftUnit = a == null ? dayUnit : a.unit;
                Unit rightUnit = b == null ? lotUnit : b.unit;
                if (leftUnit == null || rightUnit == null) {
                    unitsComplete = false;
                    break;
                }
                Unit unit = leftUnit == rightUnit ? leftUnit : Unit.KG;
                BigDecimal left = quantity(a, unit, kgPerBox.get(code));
                BigDecimal right = quantity(b, unit, kgPerBox.get(code));
                if ((a != null && left == null) || (b != null && right == null)) {
                    unitsComplete = false;
                    break;
                }
                BigDecimal delta = (left == null ? BigDecimal.ZERO : left)
                        .subtract(right == null ? BigDecimal.ZERO : right);
                BigDecimal tolerance = unit == Unit.BOX ? BigDecimal.ZERO :
                        policy.limit(maxMagnitude(left, right));
                if (a != null && b != null && delta.abs().compareTo(tolerance) <= 0) {
                    equal.add(new Key(date, code));
                } else if (delta.abs().compareTo(tolerance) > 0) {
                    foundToday++;
                    if (differences.size() + dayDifferences.size() < MAX_DIFFERENCES) {
                        dayDifferences.add(new Difference(date, code, unit,
                                side(day.workbook.name(), a, left), side(lot.workbook.name(), b, right), delta));
                    }
                }
            }
            if (!unitsComplete) {
                unchecked.add(new Unchecked(date, null, Reason.UNIT_UNAVAILABLE));
                continue;
            }
            checked++;
            matched.addAll(equal);
            found += foundToday;
            differences.addAll(dayDifferences);
        }
        return new Result(checked, found, unchecked, differences, matched);
    }

    private static final Comparator<Key> BUSINESS_KEY = Comparator.comparing(Key::code)
            .thenComparing(Key::batch, Comparator.nullsFirst(Comparator.naturalOrder()));

    static RecordedResult compareRecorded(RecordedScope scope, List<Workbook> books, Map<String, Profile> profiles,
                                          List<SavedOutput> production, List<SavedOutput> uploaded,
                                          Map<String, BigDecimal> conversions, ImportReconTolerance policy,
                                          BiFunction<Sheet, Profile, List<Row>> load) {
        var sources = sources(books, profiles, load, true);
        if (sources == null) return RecordedResult.unchecked(Reason.INPUT_LIMIT);
        Map<LocalDate, Map<Key, Total>> day = new TreeMap<>();
        Map<LocalDate, Map<Key, Total>> batch = new TreeMap<>();
        Map<LocalDate, Map<Key, Total>> importedDay = new TreeMap<>();
        for (SavedOutput row : production) {
            addSaved(day, row, null);
            if (row.batch() != null) addSaved(batch, row, row.batch());
        }
        uploaded.forEach(row -> addSaved(importedDay, row, null));
        Set<LocalDate> dates = sourceDates(sources);
        dates.addAll(day.keySet());
        dates.addAll(importedDay.keySet());
        dates.removeIf(date -> date.isBefore(scope.from()) || date.isAfter(scope.to()));
        var comparison = new RecordedComparison(conversions, policy);
        if (dates.isEmpty()) {
            for (Role role : Role.values()) {
                boolean noWorkbook = sources.get(role).isEmpty();
                comparison.warning(new Unchecked(null, role,
                        noWorkbook ? Reason.MISSING_SOURCE : Reason.INCOMPLETE_SOURCE, scope.name(role), null, null));
            }
        }
        for (LocalDate date : dates) {
            comparison.compareDay(date, scope, sources.get(Role.OUTPUT_BY_DAY), day.getOrDefault(date, Map.of()),
                    importedDay.getOrDefault(date, Map.of()));
            comparison.compareBatches(date, scope, sources.get(Role.OUTPUT_BY_LOT), batch.getOrDefault(date, Map.of()));
        }
        return new RecordedResult(comparison.days, comparison.batches, comparison.found,
                comparison.warnings, comparison.differences);
    }

    private static void addSaved(Map<LocalDate, Map<Key, Total>> totals, SavedOutput row, String batch) {
        Total total = totals.computeIfAbsent(row.date(), ignored -> new HashMap<>())
                .computeIfAbsent(new Key(row.date(), row.code(), batch), ignored -> new Total());
        if (row.quantity() == null || row.unit() == null) {
            total.mixedUnits = true;
        } else {
            total.add(null, batch, row.quantity(), row.unit());
        }
    }

    private static final class RecordedComparison {
        final List<Unchecked> warnings = new ArrayList<>();
        final List<Difference> differences = new ArrayList<>();
        final Map<String, BigDecimal> conversions;
        final ImportReconTolerance policy;
        int days;
        int batches;
        int found;

        RecordedComparison(Map<String, BigDecimal> conversions, ImportReconTolerance policy) {
            this.conversions = conversions;
            this.policy = policy;
        }

        void warning(Unchecked warning) {
            warnings.add(warning);
        }

        SourceFile source(LocalDate date, RecordedScope scope, Role role, List<SourceFile> files) {
            List<Unchecked> reasons = new ArrayList<>();
            SourceFile source = completeFile(files, date, role, reasons);
            for (Unchecked item : reasons) {
                warning(new Unchecked(date, role, item.reason(), scope.name(role), null, null));
            }
            return source;
        }

        void compareDay(LocalDate date, RecordedScope scope, List<SourceFile> files, Map<Key, Total> production,
                        Map<Key, Total> uploaded) {
            SourceFile workbook = source(date, scope, Role.OUTPUT_BY_DAY, files);
            if (workbook == null) return;
            Map<String, Total> originals = workbook.days.get(date);
            Set<Key> keys = new TreeSet<>(BUSINESS_KEY);
            keys.addAll(production.keySet());
            keys.addAll(uploaded.keySet());
            originals.keySet().forEach(code -> keys.add(new Key(date, code)));
            boolean compared = false;
            for (Key key : keys) {
                // Select one baseline per product so uploads neither double-count nor hide formal output.
                Total upload = uploaded.get(key);
                Total saved = upload == null ? production.get(key) : upload;
                String baseline = upload == null ? "RECORDED_PRODUCTION" : "RECORDED_UPLOAD";
                compared |= compare(key, saved, originals.get(key.code()), baseline, workbook,
                        Role.OUTPUT_BY_DAY, scope.daySource());
            }
            if (compared) days++;
        }

        void compareBatches(LocalDate date, RecordedScope scope, List<SourceFile> files, Map<Key, Total> saved) {
            Role role = Role.OUTPUT_BY_LOT;
            List<Unchecked> reasons = new ArrayList<>();
            SourceFile workbook = completeFile(files, date, role, reasons);
            if (workbook == null) {
                Reason reason = reasons.getFirst().reason();
                if (reason == Reason.MISSING_SOURCE && !saved.isEmpty()) {
                    saved.keySet().stream().sorted(BUSINESS_KEY).forEach(key -> warning(new Unchecked(
                            date, role, reason, scope.batchSource(), key.code(), key.batch())));
                } else {
                    warning(new Unchecked(date, role, reason, scope.batchSource(), null, null));
                }
                return;
            }
            Map<Key, Total> originals = workbook.batches.getOrDefault(date, Map.of());
            Set<Key> keys = new TreeSet<>(BUSINESS_KEY);
            keys.addAll(saved.keySet());
            keys.addAll(originals.keySet());
            for (Key key : keys) {
                if (compare(key, saved.get(key), originals.get(key), "RECORDED_PRODUCTION", workbook, role,
                        scope.batchSource())) batches++;
            }
        }

        boolean compare(Key key, Total saved, Total original, String baseline, SourceFile workbook, Role role,
                        String sourceName) {
            if (role == Role.OUTPUT_BY_LOT && original == null) {
                warning(new Unchecked(key.date(), role, Reason.MISSING_SOURCE, sourceName, key.code(), key.batch()));
                return false;
            }
            if (key.code().isEmpty() || (role == Role.OUTPUT_BY_LOT && saved == null)) {
                warning(new Unchecked(key.date(), null, Reason.MISSING_RECORDED_OUTPUT, null, key.code(), key.batch()));
                return false;
            }
            Unit savedUnit = saved == null ? original.unit : saved.unit;
            Unit originalUnit = original == null ? savedUnit : original.unit;
            Unit unit = savedUnit == originalUnit ? savedUnit : Unit.KG;
            BigDecimal coefficient = conversions.get(key.code());
            BigDecimal left = quantity(saved, unit, coefficient);
            BigDecimal right = quantity(original, unit, coefficient);
            if ((saved != null && left == null) || (original != null && right == null)) {
                warning(new Unchecked(key.date(), role, Reason.UNIT_UNAVAILABLE, sourceName, key.code(), key.batch()));
                return false;
            }
            BigDecimal delta = (left == null ? BigDecimal.ZERO : left)
                    .subtract(right == null ? BigDecimal.ZERO : right);
            if (delta.abs().compareTo(unit == Unit.BOX ? BigDecimal.ZERO : policy.limit(maxMagnitude(left, right))) > 0) {
                found++;
                if (differences.size() < MAX_DIFFERENCES) {
                    differences.add(new Difference(key.date(), key.code(), unit, side(baseline, saved, left),
                            side(workbook.workbook.name(), original, right), delta, key.batch(), true));
                }
            }
            return true;
        }
    }

    private static void readSheet(Sheet sheet, Profile profile, SourceFile source, List<Row> rows,
                                  boolean collectBatches) {
        LocalDate sheetDate = date(sheet.name());
        LocalDate fixedDate = profile.dateColumn() == null ? sheetDate : null;
        if (rows.isEmpty() || rows.size() != sheet.expectedRows()
                || profile.dateColumn() == null && fixedDate == null) {
            source.markIncomplete(fixedDate);
            return;
        }
        for (int i = 0; i < rows.size(); i++) {
            if (rows.get(i).index() != i) {
                source.markIncomplete(fixedDate);
                return;
            }
        }
        LocalDate currentDate = fixedDate;
        for (Row row : rows) {
            if (profile.dateColumn() != null && text(row.date()) != null) currentDate = date(row.date());
            String code = text(row.code());
            String lot = text(row.lot());
            BigDecimal quantity = number(row.quantity());
            if (currentDate == null || code == null || code.length() > 100 || quantity == null
                    || profile.role() == Role.OUTPUT_BY_LOT && (lot == null || lot.length() > 200)) {
                source.markIncomplete(currentDate);
                continue;
            }
            source.days.computeIfAbsent(currentDate, ignored -> new HashMap<>())
                    .computeIfAbsent(code, ignored -> new Total()).add(sheet.name(), lot, quantity, profile.unit());
            if (collectBatches && profile.role() == Role.OUTPUT_BY_LOT) {
                Key key = new Key(currentDate, code, lot);
                source.batches.computeIfAbsent(currentDate, ignored -> new HashMap<>())
                        .computeIfAbsent(key, ignored -> new Total()).add(sheet.name(), lot, quantity, profile.unit());
            }
        }
    }

    private static SourceFile completeFile(List<SourceFile> files, LocalDate date, Role role, List<Unchecked> unchecked) {
        List<SourceFile> dated = files.stream()
                .filter(file -> file.days.containsKey(date) || file.incomplete.contains(date)).toList();
        if (dated.size() > 1) {
            unchecked.add(new Unchecked(date, role, Reason.DUPLICATE_SOURCE));
        } else if (files.stream().anyMatch(file -> file.unknownDate || file.incomplete.contains(date))) {
            unchecked.add(new Unchecked(date, role, Reason.INCOMPLETE_SOURCE));
        } else if (dated.isEmpty()) {
            unchecked.add(new Unchecked(date, role, Reason.MISSING_SOURCE));
        } else {
            return dated.getFirst();
        }
        return null;
    }

    private static Unit commonUnit(Map<String, Total> totals) {
        Set<Unit> units = EnumSet.noneOf(Unit.class);
        for (Total total : totals.values()) {
            if (total.mixedUnits) return null;
            units.add(total.unit);
        }
        return units.size() == 1 ? units.iterator().next() : null;
    }

    private static BigDecimal quantity(Total total, Unit unit, BigDecimal conversion) {
        if (total == null || total.mixedUnits) return null;
        if (total.unit == unit) return total.quantity;
        return conversion == null ? null : total.quantity.multiply(conversion);
    }

    private static BigDecimal maxMagnitude(BigDecimal a, BigDecimal b) {
        return (a == null ? BigDecimal.ZERO : a.abs()).max(b == null ? BigDecimal.ZERO : b.abs());
    }

    private static Side side(String file, Total total, BigDecimal quantity) {
        return total == null ? new Side(file, List.of(), List.of(), null) : total.side(file, quantity);
    }

    private static String text(String value) {
        return value == null || value.isBlank() ? null : value.strip();
    }

    static BigDecimal number(String raw) {
        String value = text(raw);
        if (value == null || !value.matches("[+]?[0-9]{1,10}(\\.[0-9]{1,6})?")) return null;
        BigDecimal number = new BigDecimal(value);
        return number.compareTo(MAX_QUANTITY) <= 0 ? number : null;
    }

    static LocalDate date(String raw) {
        String value = text(raw);
        if (value == null) return null;
        if (value.matches("[0-9]{5}(\\.0+)?")) {
            int serial = Integer.parseInt(value.substring(0, 5));
            return serial >= 36526 && serial <= 73050 ? DateUtil.getLocalDateTime(serial).toLocalDate() : null;
        }
        if (value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}[T ][0-9]{2}:[0-9]{2}.*")) {
            try {
                return java.time.LocalDateTime.parse(value.replace(' ', 'T')).toLocalDate();
            } catch (DateTimeParseException e) {
                return null;
            }
        }
        value = value.replace('年', '-').replace('月', '-').replace("日", "").replace('/', '-').replace('.', '-');
        if (!value.matches("[0-9]{4}-[0-9]{1,2}-[0-9]{1,2}")) return null;
        try {
            return LocalDate.parse(value, DateTimeFormatter.ofPattern("uuuu-M-d")
                    .withResolverStyle(java.time.format.ResolverStyle.STRICT));
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
