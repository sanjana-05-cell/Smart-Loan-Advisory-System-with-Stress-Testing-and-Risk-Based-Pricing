import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.Year;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Scanner;

/**
 * SmartLend - Explainable, asset-aware loan advisor.
 *
 * Features:
 *  1. Asset-aware valuation (vehicle depreciation, property, savings)
 *  2. Risk score (0-100) that includes a resilience (stress test) component
 *  3. Dynamic risk-based interest rate pricing
 *  4. Explainable decisions + counter-offer engine
 *  5. Fraud / consistency flags (repeat applications, unusual assets)
 *  6. Repayment modes: EMI, lump sum, hybrid
 *  7. SQLite database: applicants, applications, vehicles, repayment schedule
 *  8. Prepayment simulator (interest saved) and portfolio dashboard
 *
 * Compile: javac -cp sqlite-jdbc.jar SmartLend.java
 * Run    : java -cp .;sqlite-jdbc.jar SmartLend      (Windows)
 *          java -cp .:sqlite-jdbc.jar SmartLend      (Linux / Mac)
 */
public class SmartLend {

    // ---------- Configurable policy ----------
    static final double BASE_RATE = 9.0;                  // % per year before risk premium
    static final double VEHICLE_DEPRECIATION = 0.15;      // per year
    static final double FAMILY_EXPENSE_PER_MEMBER = 8000; // monthly estimate
    static final double MAX_FOIR = 0.50;                  // EMIs <= 50% of salary
    static final double HARD_FOIR = 0.60;                 // used for stress survival and scoring
    static final int MIN_AGE = 21;
    static final int MAX_AGE = 60;
    static final double MIN_COVER = 0.5;                  // assets / loan
    static final int MIN_SCORE = 55;
    static final int CONDITIONAL_BELOW = 70;

    static final String DB_URL = "jdbc:sqlite:smartlend.db";
    static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    static final Scanner sc = new Scanner(System.in);
    static Connection conn;

    // ---------- Models ----------
    static class Vehicle {
        String name;
        double price;
        int year;
        double currentValue;
    }

    static class Profile {
        String name;
        String phone;
        int age;
        double salary;
        double existingEmi;
        int family;
        double savings;
        double propertyValue;
        List<Vehicle> vehicles = new ArrayList<>();

        double vehiclesTotal() {
            double t = 0;
            for (Vehicle v : vehicles) {
                t += v.currentValue;
            }
            return t;
        }

        double assetsTotal() {
            return savings + propertyValue + vehiclesTotal();
        }

        double liquidTotal() {
            return savings + vehiclesTotal();
        }
    }

    static class Core {
        double emi, foir, leftOver, cover, familyCost;
    }

    static class Result {
        Core base;
        Core stressIncome, stressRate, stressFamily;
        int resilience;
        int score;
        String decision;
        List<String> reasons = new ArrayList<>();
        List<String> conditions = new ArrayList<>();
        List<String> flags = new ArrayList<>();

        boolean isApproved() {
            return decision.startsWith("APPROVED");
        }
    }

    // ---------- Input helpers ----------
    static double askDouble(String msg) {
        while (true) {
            System.out.print(msg);
            String line = sc.nextLine().trim();
            try {
                double v = Double.parseDouble(line);
                if (v < 0) {
                    System.out.println("  Negative number is not allowed.");
                    continue;
                }
                return v;
            } catch (NumberFormatException e) {
                System.out.println("  Please enter a number.");
            }
        }
    }

    static int askInt(String msg) {
        while (true) {
            System.out.print(msg);
            String line = sc.nextLine().trim();
            try {
                int v = Integer.parseInt(line);
                if (v < 0) {
                    System.out.println("  Negative number is not allowed.");
                    continue;
                }
                return v;
            } catch (NumberFormatException e) {
                System.out.println("  Please enter a whole number.");
            }
        }
    }

    static int askIntRange(String msg, int min, int max) {
        while (true) {
            int v = askInt(msg);
            if (v >= min && v <= max) {
                return v;
            }
            System.out.println("  Value must be between " + min + " and " + max + ".");
        }
    }

    static String askText(String msg) {
        while (true) {
            System.out.print(msg);
            String s = sc.nextLine().trim();
            if (!s.isEmpty()) {
                return s;
            }
            System.out.println("  This cannot be empty.");
        }
    }

    static String askPhone() {
        while (true) {
            String s = askText("Phone number (10 digits, used as unique ID): ");
            if (s.matches("\\d{10}")) {
                return s;
            }
            System.out.println("  Enter exactly 10 digits.");
        }
    }

    // ---------- Finance maths ----------
    static double calcEmi(double principal, double annualRate, int years) {
        int n = years * 12;
        double r = annualRate / 12 / 100;
        if (r == 0) {
            return principal / n;
        }
        double f = Math.pow(1 + r, n);
        return principal * r * f / (f - 1);
    }

    static double maxLoanForEmi(double emi, double annualRate, int years) {
        int n = years * 12;
        double r = annualRate / 12 / 100;
        if (r == 0) {
            return emi * n;
        }
        double f = Math.pow(1 + r, n);
        return emi * (f - 1) / (r * f);
    }

    static double vehicleValue(double price, int yearBought) {
        int age = Math.max(0, Year.now().getValue() - yearBought);
        return price * Math.pow(1 - VEHICLE_DEPRECIATION, age);
    }

    static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    static String rs(double v) {
        return String.format("Rs %,.0f", v);
    }

    /** Month-by-month schedule: {month, emi, principal, interest, balance}. */
    static List<double[]> buildSchedule(double amount, int years, double rate) {
        List<double[]> rows = new ArrayList<>();
        double emi = calcEmi(amount, rate, years);
        double r = rate / 12 / 100;
        double bal = amount;
        int n = years * 12;
        for (int m = 1; m <= n; m++) {
            double interest = bal * r;
            double principal = emi - interest;
            bal = Math.max(0, bal - principal);
            if (m == n) {
                bal = 0;
            }
            rows.add(new double[] {m, emi, principal, interest, bal});
        }
        return rows;
    }

    // ---------- Decision engine ----------
    static Core core(Profile p, double salary, int family, double amount, int years, double rate) {
        Core c = new Core();
        c.emi = calcEmi(amount, rate, years);
        c.familyCost = family * FAMILY_EXPENSE_PER_MEMBER;
        double totalEmi = p.existingEmi + c.emi;
        c.foir = salary > 0 ? totalEmi / salary : 1.0;
        c.leftOver = salary - totalEmi - c.familyCost;
        c.cover = amount > 0 ? p.assetsTotal() / amount : 0;
        return c;
    }

    static boolean survives(Core c) {
        return c.leftOver >= 0 && c.foir <= HARD_FOIR;
    }

    static Result evaluate(Profile p, double amount, int years, double rate) {
        Result r = new Result();
        r.base = core(p, p.salary, p.family, amount, years, rate);
        r.stressIncome = core(p, p.salary * 0.8, p.family, amount, years, rate);
        r.stressRate = core(p, p.salary, p.family, amount, years, rate + 2);
        r.stressFamily = core(p, p.salary, p.family + 1, amount, years, rate);
        r.resilience = (survives(r.stressIncome) ? 1 : 0)
                + (survives(r.stressRate) ? 1 : 0)
                + (survives(r.stressFamily) ? 1 : 0);

        Core c = r.base;
        if (p.age < MIN_AGE || p.age > MAX_AGE) {
            r.reasons.add("Age must be between " + MIN_AGE + " and " + MAX_AGE + ".");
        }
        if (p.age + years > 65) {
            r.reasons.add("Loan would end after age 65.");
        }
        if (c.foir > MAX_FOIR) {
            r.reasons.add(String.format("EMI burden %.0f%% is above the %.0f%% limit.",
                    c.foir * 100, MAX_FOIR * 100));
        }
        if (c.leftOver < 0) {
            r.reasons.add("Salary cannot cover EMIs plus family expenses.");
        }
        if (c.cover < MIN_COVER) {
            r.reasons.add("Assets cover less than 50% of the loan.");
        }

        double foirPts = clamp(35 * (1 - c.foir / HARD_FOIR), 0, 35);
        double surplusPts = p.salary > 0 ? clamp(25 * (c.leftOver / p.salary) / 0.30, 0, 25) : 0;
        double coverPts = clamp(15 * c.cover / 2.0, 0, 15);
        double agePts = (p.age + years <= 60) ? 10 : (p.age + years <= 65 ? 5 : 0);
        double resPts = r.resilience * 5;
        r.score = (int) Math.round(foirPts + surplusPts + coverPts + agePts + resPts);

        if (r.reasons.isEmpty() && r.score < MIN_SCORE) {
            r.reasons.add("Risk score " + r.score + " is below the minimum of " + MIN_SCORE + ".");
        }

        if (!r.reasons.isEmpty()) {
            r.decision = "REJECTED";
        } else if (r.score < CONDITIONAL_BELOW) {
            r.decision = "APPROVED WITH CONDITIONS";
            r.conditions.add("Add a co-applicant or guarantor.");
            r.conditions.add("Keep a reserve of at least 3 months of EMI in savings.");
        } else {
            r.decision = "APPROVED";
        }
        return r;
    }

    /** Dynamic risk-based pricing: safer borrowers get a cheaper rate. */
    static double riskPremium(int score) {
        if (score >= 80) {
            return 0.0;
        }
        if (score >= 65) {
            return 1.0;
        }
        if (score >= 50) {
            return 2.5;
        }
        return 4.0;
    }

    static String riskLabel(int score) {
        if (score >= 75) {
            return "LOW RISK";
        }
        if (score >= 55) {
            return "MEDIUM RISK";
        }
        return "HIGH RISK";
    }

    // ---------- Database ----------
    static void initDb() throws SQLException {
        conn = DriverManager.getConnection(DB_URL);
        try (Statement st = conn.createStatement()) {
            st.execute("PRAGMA foreign_keys = ON");
            st.execute("CREATE TABLE IF NOT EXISTS applicants ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "name TEXT NOT NULL, "
                    + "phone TEXT NOT NULL UNIQUE, "
                    + "created_at TEXT NOT NULL)");
            st.execute("CREATE TABLE IF NOT EXISTS applications ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "applicant_id INTEGER NOT NULL, "
                    + "applied_at TEXT NOT NULL, "
                    + "age INTEGER, salary REAL, existing_emi REAL, family INTEGER, "
                    + "savings REAL, property_value REAL, vehicles_value REAL, "
                    + "amount REAL, years INTEGER, rate REAL, emi REAL, "
                    + "score INTEGER, resilience INTEGER, decision TEXT, flags TEXT, "
                    + "FOREIGN KEY(applicant_id) REFERENCES applicants(id))");
            st.execute("CREATE TABLE IF NOT EXISTS vehicles ("
                    + "id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "application_id INTEGER NOT NULL, "
                    + "name TEXT, price REAL, year INTEGER, current_value REAL, "
                    + "FOREIGN KEY(application_id) REFERENCES applications(id))");
            st.execute("CREATE TABLE IF NOT EXISTS schedule ("
                    + "application_id INTEGER NOT NULL, month INTEGER NOT NULL, "
                    + "emi REAL, principal REAL, interest REAL, balance REAL, "
                    + "PRIMARY KEY(application_id, month), "
                    + "FOREIGN KEY(application_id) REFERENCES applications(id))");
        }
    }

    static int findOrCreateApplicant(String name, String phone) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT id FROM applicants WHERE phone = ?")) {
            ps.setString(1, phone);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO applicants(name, phone, created_at) VALUES(?,?,?)",
                Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, name);
            ps.setString(2, phone);
            ps.setString(3, LocalDateTime.now().format(TS));
            ps.executeUpdate();
            try (ResultSet k = ps.getGeneratedKeys()) {
                if (k.next()) {
                    return k.getInt(1);
                }
            }
        }
        throw new SQLException("Could not create applicant record.");
    }

    static int countApplications(int applicantId, String sinceTs, String decisionOrNull) throws SQLException {
        String sql = "SELECT COUNT(*) FROM applications WHERE applicant_id = ? AND applied_at >= ?";
        if (decisionOrNull != null) {
            sql += " AND decision = ?";
        }
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, applicantId);
            ps.setString(2, sinceTs);
            if (decisionOrNull != null) {
                ps.setString(3, decisionOrNull);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    /** Fraud / consistency checks that can push an approval to manual review. */
    static List<String> collectFlags(Profile p, int applicantId) throws SQLException {
        List<String> flags = new ArrayList<>();
        String since30 = LocalDateTime.now().minusDays(30).format(TS);
        int recent = countApplications(applicantId, since30, null);
        int recentRejected = countApplications(applicantId, since30, "REJECTED");
        if (recent >= 2) {
            flags.add("Loan-shopping pattern: " + recent + " applications in the last 30 days.");
        }
        if (recentRejected >= 1) {
            flags.add("Previously rejected in the last 30 days.");
        }
        if (p.salary > 0 && p.assetsTotal() > p.salary * 300) {
            flags.add("Declared assets are unusually high compared to income. Verify documents.");
        }
        if (p.existingEmi > p.salary) {
            flags.add("Existing EMI is higher than salary. Verify income proof.");
        }
        return flags;
    }

    static int saveApplication(int applicantId, Profile p, double amount, int years, double rate, Result r)
            throws SQLException {
        conn.setAutoCommit(false);
        try {
            int appId;
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO applications(applicant_id, applied_at, age, salary, existing_emi, family, "
                            + "savings, property_value, vehicles_value, amount, years, rate, emi, score, "
                            + "resilience, decision, flags) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                ps.setInt(1, applicantId);
                ps.setString(2, LocalDateTime.now().format(TS));
                ps.setInt(3, p.age);
                ps.setDouble(4, p.salary);
                ps.setDouble(5, p.existingEmi);
                ps.setInt(6, p.family);
                ps.setDouble(7, p.savings);
                ps.setDouble(8, p.propertyValue);
                ps.setDouble(9, p.vehiclesTotal());
                ps.setDouble(10, amount);
                ps.setInt(11, years);
                ps.setDouble(12, rate);
                ps.setDouble(13, r.base.emi);
                ps.setInt(14, r.score);
                ps.setInt(15, r.resilience);
                ps.setString(16, r.decision);
                ps.setString(17, String.join(" | ", r.flags));
                ps.executeUpdate();
                try (ResultSet k = ps.getGeneratedKeys()) {
                    if (!k.next()) {
                        throw new SQLException("No application id returned.");
                    }
                    appId = k.getInt(1);
                }
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO vehicles(application_id, name, price, year, current_value) VALUES(?,?,?,?,?)")) {
                for (Vehicle v : p.vehicles) {
                    ps.setInt(1, appId);
                    ps.setString(2, v.name);
                    ps.setDouble(3, v.price);
                    ps.setInt(4, v.year);
                    ps.setDouble(5, v.currentValue);
                    ps.addBatch();
                }
                ps.executeBatch();
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO schedule(application_id, month, emi, principal, interest, balance) "
                            + "VALUES(?,?,?,?,?,?)")) {
                for (double[] row : buildSchedule(amount, years, rate)) {
                    ps.setInt(1, appId);
                    ps.setInt(2, (int) row[0]);
                    ps.setDouble(3, row[1]);
                    ps.setDouble(4, row[2]);
                    ps.setDouble(5, row[3]);
                    ps.setDouble(6, row[4]);
                    ps.addBatch();
                }
                ps.executeBatch();
            }

            conn.commit();
            return appId;
        } catch (SQLException e) {
            conn.rollback();
            throw e;
        } finally {
            conn.setAutoCommit(true);
        }
    }

    // ---------- Data collection ----------
    static Profile collectProfile() {
        System.out.println("\n=== APPLICANT DETAILS ===");
        Profile p = new Profile();
        p.name = askText("Name: ");
        p.phone = askPhone();
        p.age = askIntRange("Age (18-100): ", 18, 100);
        p.salary = askDouble("Monthly salary (net): ");
        p.existingEmi = askDouble("Current total monthly EMI (0 if none): ");
        p.family = askIntRange("Family members including you (1-15): ", 1, 15);
        p.savings = askDouble("Savings / FD / liquid cash: ");
        p.propertyValue = askDouble("Property / land current value (0 if none): ");

        int count = askIntRange("Number of vehicles (0-10): ", 0, 10);
        int thisYear = Year.now().getValue();
        for (int i = 1; i <= count; i++) {
            System.out.println("  -- Vehicle " + i + " --");
            Vehicle v = new Vehicle();
            v.name = askText("  Name/Model: ");
            v.price = askDouble("  Purchase price: ");
            v.year = askIntRange("  Purchase year (1980-" + thisYear + "): ", 1980, thisYear);
            v.currentValue = vehicleValue(v.price, v.year);
            p.vehicles.add(v);
        }
        return p;
    }

    // ---------- Report ----------
    static void printProfile(Profile p, Result r) {
        System.out.println("\n--- FINANCIAL PROFILE ---");
        System.out.println("Salary               : " + rs(p.salary));
        System.out.println("Family expense (est.): " + rs(r.base.familyCost));
        System.out.println("Existing EMI         : " + rs(p.existingEmi));
        if (p.vehicles.isEmpty()) {
            System.out.println("Vehicles             : none");
        }
        for (Vehicle v : p.vehicles) {
            System.out.println("Vehicle              : " + v.name + " (" + v.year + ") now worth "
                    + rs(v.currentValue));
        }
        System.out.println("Total assets         : " + rs(p.assetsTotal()));
        System.out.println("Liquid assets        : " + rs(p.liquidTotal()));
    }

    static void printDecision(Result r, double amount, int years, double rate) {
        Core c = r.base;
        System.out.println("\n--- LOAN ANALYSIS ---");
        System.out.println("Request              : " + rs(amount) + " for " + years + " years");
        System.out.println(String.format("Quoted rate          : %.2f%% (base %.1f%% + risk premium %.1f%%)",
                rate, BASE_RATE, rate - BASE_RATE));
        System.out.println("Monthly EMI          : " + rs(c.emi));
        System.out.println("Total repayment      : " + rs(c.emi * years * 12));
        System.out.println("Total interest       : " + rs(c.emi * years * 12 - amount));
        System.out.println(String.format("EMI burden (FOIR)    : %.0f%%", c.foir * 100));
        System.out.println("Money left monthly   : " + rs(c.leftOver));
        System.out.println(String.format("Asset cover          : %.1fx", c.cover));
        System.out.println("Resilience           : " + r.resilience + "/3 stress tests survived");
        System.out.println("Risk score           : " + r.score + "/100 (" + riskLabel(r.score) + ")");
        System.out.println("\nDECISION             : " + r.decision);
        for (String reason : r.reasons) {
            System.out.println("  * " + reason);
        }
        for (String cond : r.conditions) {
            System.out.println("  + Condition: " + cond);
        }
        for (String flag : r.flags) {
            System.out.println("  ! Flag: " + flag);
        }
        if (r.decision.equals("MANUAL REVIEW")) {
            System.out.println("  Application passed the rules but needs an officer to verify the flags.");
        }
    }

    static void printRepaymentModes(Profile p, double amount, int years, double rate, Result r) {
        System.out.println("\n--- REPAYMENT OPTIONS ---");
        System.out.println("1) Monthly EMI  : " + (r.isApproved() ? "Possible" : "Not advisable")
                + " (" + rs(r.base.emi) + "/month)");

        boolean lumpOk = p.liquidTotal() >= amount;
        System.out.println("2) Full lump sum: " + (lumpOk ? "Possible" : "Not possible")
                + " (liquid " + rs(p.liquidTotal()) + ")");

        double lump = p.liquidTotal() * 0.5;
        double remaining = Math.max(0, amount - lump);
        if (remaining <= 0) {
            System.out.println("3) Hybrid       : Fully payable from half of liquid assets");
        } else {
            Result h = evaluate(p, remaining, years, rate);
            System.out.println("3) Hybrid       : Pay " + rs(lump) + " upfront, EMI on " + rs(remaining)
                    + " = " + rs(h.base.emi) + "/month -> " + (h.isApproved() ? "Possible" : "Not advisable"));
        }
    }

    static void printCounterOffer(Profile p, double amount, int years, double rate) {
        System.out.println("\n--- COUNTER OFFER ---");
        double familyCost = p.family * FAMILY_EXPENSE_PER_MEMBER;
        double byFoir = p.salary * MAX_FOIR - p.existingEmi;
        double byBudget = p.salary - p.existingEmi - familyCost;
        double safeEmi = Math.max(0, Math.min(byFoir, byBudget));
        double byEmi = maxLoanForEmi(safeEmi, rate, years);
        double byAssets = p.assetsTotal() / MIN_COVER;
        double maxLoan = Math.min(byEmi, byAssets);

        System.out.println("Safe EMI limit       : " + rs(safeEmi) + "/month");
        System.out.println("Max safe loan amount : " + rs(maxLoan) + " for " + years + " years");

        for (int y = 1; y <= 25; y++) {
            if (p.age + y > 65) {
                break;
            }
            Result t = evaluate(p, amount, y, rate);
            if (t.isApproved()) {
                System.out.println("Shortest tenure that works for " + rs(amount) + ": " + y
                        + " years (EMI " + rs(t.base.emi) + ")");
                return;
            }
        }
        double needed = Math.max(0, amount - maxLoan);
        System.out.println("No tenure works for " + rs(amount) + ". Reduce the loan or add about "
                + rs(needed) + " as down payment.");
    }

    static void printStressTests(Result r) {
        System.out.println("\n--- STRESS TEST (what if life gets harder?) ---");
        System.out.println("Income drops 20%      : " + (survives(r.stressIncome) ? "SAFE" : "UNSAFE")
                + " (left " + rs(r.stressIncome.leftOver) + "/month)");
        System.out.println("Rate rises by 2%      : " + (survives(r.stressRate) ? "SAFE" : "UNSAFE")
                + " (EMI " + rs(r.stressRate.emi) + ")");
        System.out.println("One more family member: " + (survives(r.stressFamily) ? "SAFE" : "UNSAFE")
                + " (left " + rs(r.stressFamily.leftOver) + "/month)");
    }

    static void printSchedulePreview(double amount, int years, double rate) {
        System.out.println("\n--- REPAYMENT SCHEDULE (first 6 months) ---");
        System.out.println(String.format("%-6s %10s %10s %10s %12s", "Month", "EMI", "Principal", "Interest", "Balance"));
        List<double[]> rows = buildSchedule(amount, years, rate);
        int limit = Math.min(6, rows.size());
        for (int i = 0; i < limit; i++) {
            double[] w = rows.get(i);
            System.out.println(String.format("%-6d %,10.0f %,10.0f %,10.0f %,12.0f",
                    (int) w[0], w[1], w[2], w[3], w[4]));
        }
        System.out.println("(Full schedule of " + rows.size() + " months saved in the database.)");
    }

    // ---------- Menu actions ----------
    static void newApplication() throws SQLException {
        Profile p = collectProfile();

        System.out.println("\n=== LOAN REQUEST ===");
        double amount;
        do {
            amount = askDouble("Loan amount (more than 0): ");
        } while (amount <= 0);
        int years = askIntRange("Tenure in years (1-30): ", 1, 30);

        // Two-pass pricing: score at base rate, then apply the risk premium.
        Result first = evaluate(p, amount, years, BASE_RATE);
        double rate = BASE_RATE + riskPremium(first.score);
        Result r = evaluate(p, amount, years, rate);

        int applicantId = findOrCreateApplicant(p.name, p.phone);
        r.flags = collectFlags(p, applicantId);
        if (!r.flags.isEmpty() && r.isApproved()) {
            r.decision = "MANUAL REVIEW";
        }

        System.out.println("\n==================================================");
        System.out.println(" SMARTLEND REPORT - " + p.name);
        System.out.println("==================================================");
        printProfile(p, r);
        printDecision(r, amount, years, rate);
        printRepaymentModes(p, amount, years, rate, r);
        if (r.decision.equals("REJECTED")) {
            printCounterOffer(p, amount, years, rate);
        }
        printStressTests(r);
        printSchedulePreview(amount, years, rate);

        int appId = saveApplication(applicantId, p, amount, years, rate, r);
        System.out.println("\nSaved to database as Application ID: " + appId);
    }

    static void printApplicationRows(ResultSet rs) throws SQLException {
        System.out.println(String.format("%-4s %-17s %-12s %-10s %10s %3s %5s %9s %5s  %s",
                "ID", "Time", "Name", "Phone", "Amount", "Yrs", "Rate", "EMI", "Score", "Decision"));
        int shown = 0;
        while (rs.next()) {
            System.out.println(String.format("%-4d %-17s %-12s %-10s %,10.0f %3d %5.2f %,9.0f %5d  %s",
                    rs.getInt("id"), rs.getString("applied_at").substring(0, 16),
                    shorten(rs.getString("name"), 12), rs.getString("phone"),
                    rs.getDouble("amount"), rs.getInt("years"), rs.getDouble("rate"),
                    rs.getDouble("emi"), rs.getInt("score"), rs.getString("decision")));
            shown++;
        }
        if (shown == 0) {
            System.out.println("(no records)");
        }
    }

    static String shorten(String s, int n) {
        return s.length() <= n ? s : s.substring(0, n);
    }

    static void viewRecent() throws SQLException {
        System.out.println("\n=== LAST 20 APPLICATIONS ===");
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT a.id, a.applied_at, p.name, p.phone, a.amount, a.years, a.rate, a.emi, a.score, a.decision "
                        + "FROM applications a JOIN applicants p ON p.id = a.applicant_id "
                        + "ORDER BY a.id DESC LIMIT 20");
             ResultSet rs = ps.executeQuery()) {
            printApplicationRows(rs);
        }
    }

    static void searchByPhone() throws SQLException {
        String phone = askText("Enter applicant phone number: ");
        System.out.println("\n=== HISTORY FOR " + phone + " ===");
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT a.id, a.applied_at, p.name, p.phone, a.amount, a.years, a.rate, a.emi, a.score, a.decision "
                        + "FROM applications a JOIN applicants p ON p.id = a.applicant_id "
                        + "WHERE p.phone = ? ORDER BY a.id DESC")) {
            ps.setString(1, phone);
            try (ResultSet rs = ps.executeQuery()) {
                printApplicationRows(rs);
            }
        }
    }

    static void prepaymentSimulator() throws SQLException {
        int id = askInt("Application ID: ");
        double amount;
        double rate;
        int years;
        double emi;
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT amount, rate, years, emi FROM applications WHERE id = ?")) {
            ps.setInt(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    System.out.println("No application with that ID.");
                    return;
                }
                amount = rs.getDouble(1);
                rate = rs.getDouble(2);
                years = rs.getInt(3);
                emi = rs.getDouble(4);
            }
        }

        double extra = askDouble("Extra amount you can pay every month: ");
        double r = rate / 12 / 100;
        double bal = amount;
        double interestPaid = 0;
        int months = 0;
        while (bal > 0.01 && months < 1200) {
            double interest = bal * r;
            double pay = Math.min(emi + extra, bal + interest);
            bal -= (pay - interest);
            interestPaid += interest;
            months++;
        }

        int originalMonths = years * 12;
        double originalInterest = emi * originalMonths - amount;
        System.out.println("\n--- PREPAYMENT SIMULATOR ---");
        System.out.println("Original EMI         : " + rs(emi) + " for " + originalMonths + " months");
        System.out.println("With extra " + rs(extra) + "/month, loan ends in " + months + " months");
        System.out.println("Time saved           : " + Math.max(0, originalMonths - months) + " months");
        System.out.println("Interest saved       : " + rs(Math.max(0, originalInterest - interestPaid)));
    }

    static void dashboard() throws SQLException {
        System.out.println("\n=== PORTFOLIO DASHBOARD ===");
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COUNT(*), "
                        + "COALESCE(SUM(CASE WHEN decision LIKE 'APPROVED%' THEN 1 ELSE 0 END), 0), "
                        + "COALESCE(SUM(CASE WHEN decision = 'REJECTED' THEN 1 ELSE 0 END), 0), "
                        + "COALESCE(SUM(CASE WHEN decision = 'MANUAL REVIEW' THEN 1 ELSE 0 END), 0), "
                        + "COALESCE(AVG(score), 0), "
                        + "COALESCE(SUM(CASE WHEN decision LIKE 'APPROVED%' THEN amount ELSE 0 END), 0), "
                        + "COALESCE(SUM(CASE WHEN score >= 75 THEN 1 ELSE 0 END), 0), "
                        + "COALESCE(SUM(CASE WHEN score >= 55 AND score < 75 THEN 1 ELSE 0 END), 0), "
                        + "COALESCE(SUM(CASE WHEN score < 55 THEN 1 ELSE 0 END), 0) "
                        + "FROM applications");
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                int total = rs.getInt(1);
                int approved = rs.getInt(2);
                System.out.println("Total applications   : " + total);
                System.out.println("Approved             : " + approved);
                System.out.println("Rejected             : " + rs.getInt(3));
                System.out.println("Manual review        : " + rs.getInt(4));
                System.out.println(String.format("Approval rate        : %.0f%%",
                        total == 0 ? 0.0 : approved * 100.0 / total));
                System.out.println(String.format("Average risk score   : %.1f", rs.getDouble(5)));
                System.out.println("Total sanctioned     : " + rs(rs.getDouble(6)));
                System.out.println("Risk mix             : low " + rs.getInt(7) + ", medium " + rs.getInt(8)
                        + ", high " + rs.getInt(9));
            }
        }
    }

    // ---------- Main ----------
    public static void main(String[] args) {
        Locale.setDefault(Locale.US);
        try {
            initDb();
        } catch (SQLException e) {
            System.out.println("Could not open database: " + e.getMessage());
            System.out.println("Check that sqlite-jdbc.jar is on the classpath (see run steps).");
            return;
        }

        System.out.println("***** SMARTLEND: Smart Loan Advisor *****");
        boolean running = true;
        while (running) {
            System.out.println("\n1. New loan application");
            System.out.println("2. View recent applications");
            System.out.println("3. Search history by phone");
            System.out.println("4. Prepayment simulator");
            System.out.println("5. Portfolio dashboard");
            System.out.println("6. Exit");
            int choice = askInt("Choose: ");
            try {
                switch (choice) {
                    case 1:
                        newApplication();
                        break;
                    case 2:
                        viewRecent();
                        break;
                    case 3:
                        searchByPhone();
                        break;
                    case 4:
                        prepaymentSimulator();
                        break;
                    case 5:
                        dashboard();
                        break;
                    case 6:
                        running = false;
                        break;
                    default:
                        System.out.println("Please choose a number from 1 to 6.");
                }
            } catch (SQLException e) {
                System.out.println("Database error: " + e.getMessage());
            }
        }

        try {
            conn.close();
        } catch (SQLException e) {
            System.out.println("Error closing database: " + e.getMessage());
        }
        System.out.println("Thank you!");
        sc.close();
    }
}
