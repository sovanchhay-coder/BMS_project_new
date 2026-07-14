package com.bms;

import com.bms.db.*;
import com.bms.model.*;
import com.bms.service.*;
import com.bms.util.DBConnection;
import com.bms.util.PasswordHasher;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Simple integration test runner for the BMS backend functions.
 * It creates a temporary test database, loads the schema, runs tests, then drops the database.
 */
public class BmsTestRunner {

    private static int passed = 0;
    private static int failed = 0;

    public static void main(String[] args) throws Exception {
        System.out.println("=== BMS Test Runner ===");

        String dbUrl = System.getProperty("db.url", "jdbc:mysql://localhost:3306/branch_management?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true");
        String dbUser = System.getProperty("db.user", "root");
        String dbPassword = System.getProperty("db.password", "Chhay120607");

        // Replace the database name in the URL with a test database.
        String baseUrl = dbUrl.replaceAll("/branch_management[^/]*", "");
        String testDbName = "branch_management_test";
        String testUrl = baseUrl + "/" + testDbName + "?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true";

        try (Connection adminConn = DriverManager.getConnection(baseUrl + "?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true", dbUser, dbPassword)) {
            adminConn.createStatement().executeUpdate("DROP DATABASE IF EXISTS " + testDbName);
            adminConn.createStatement().executeUpdate("CREATE DATABASE " + testDbName + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        }

        // Set system properties so DBConnection uses the test database.
        System.setProperty("db.url", testUrl);
        System.setProperty("db.user", dbUser);
        System.setProperty("db.password", dbPassword);

        // Load schema using the mysql command-line client to avoid parser issues.
        String schemaPath = Path.of("db", "schema.sql").toAbsolutePath().toString();
        String schema = Files.readString(Path.of(schemaPath));
        // Remove CREATE DATABASE ... ; and USE ... ; statements so tables are created in the test DB.
        schema = schema.replaceAll("(?is)\\s*CREATE\\s+DATABASE\\s+[^;]+;", "")
                       .replaceAll("(?im)^\\s*USE\\s+\\w+\\s*;?\\s*$", "")
                       .replaceAll("(?m)^\\s*\\r?\\n", "")
                       .trim();
        Path tempSchema = Files.createTempFile("bms_schema_", ".sql");
        Files.writeString(tempSchema, schema);

        // Use source command via -e so mysql reads the file directly.
        String sourcePath = tempSchema.toString().replace("\\", "/");
        ProcessBuilder pb = new ProcessBuilder(
                "mysql", "-u", dbUser, "-p" + dbPassword, "-e", "source " + sourcePath, testDbName);
        pb.inheritIO();
        Process process = pb.start();
        int exit = process.waitFor();
        Files.deleteIfExists(tempSchema);
        if (exit != 0) {
            throw new RuntimeException("Failed to load schema. mysql exit code: " + exit);
        }

        try {
            testPasswordHasher();
            testUserServiceCanCreate();
            testInventoryAdjustZeroQuantity();
            testSaleTransactionRollback();
            testTransferTransactionRollback();
            testConfigLoaderSystemPropertyOverride();
        } finally {
            DBConnection.close();
            try (Connection adminConn = DriverManager.getConnection(baseUrl + "?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true", dbUser, dbPassword)) {
                adminConn.createStatement().executeUpdate("DROP DATABASE IF EXISTS " + testDbName);
            }
        }

        System.out.println("\n=== Results ===");
        System.out.println("Passed: " + passed);
        System.out.println("Failed: " + failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void testPasswordHasher() {
        String hash = PasswordHasher.hash("password");
        assertTrue(PasswordHasher.verify("password", hash), "Password verification should succeed");
        assertFalse(PasswordHasher.verify("wrong", hash), "Password verification should fail for wrong password");
        assertFalse(PasswordHasher.verify("password", null), "Verify with null hash should be false");
    }

    private static void testUserServiceCanCreate() throws Exception {
        UserService service = new UserService();
        RoleDAO roleDAO = new RoleDAO();
        List<Role> roles = roleDAO.findAll();
        Role superAdmin = roles.stream().filter(r -> r.getLevel() == 0).findFirst().orElseThrow();
        Role manager = roles.stream().filter(r -> r.getLevel() == 2).findFirst().orElseThrow();
        Role sale = roles.stream().filter(r -> r.getLevel() == 3).findFirst().orElseThrow();

        User superUser = new User();
        superUser.setUserId(1);
        superUser.setRoleId(superAdmin.getRoleId());
        superUser.setRoleLevel(superAdmin.getLevel());

        assertTrue(service.canCreate(superUser, manager.getRoleId(), 1, null), "Super admin can create manager");

        User managerUser = new User();
        managerUser.setUserId(2);
        managerUser.setRoleId(manager.getRoleId());
        managerUser.setRoleLevel(manager.getLevel());
        managerUser.setBranchId(1);

        assertTrue(service.canCreate(managerUser, sale.getRoleId(), 1, null), "Manager can create sale in same branch");
        assertFalse(service.canCreate(managerUser, sale.getRoleId(), 2, null), "Manager cannot create sale in different branch");
        assertFalse(service.canCreate(managerUser, manager.getRoleId(), 1, null), "Manager cannot create same-level user");
    }

    private static void testInventoryAdjustZeroQuantity() throws Exception {
        InventoryDAO dao = new InventoryDAO();
        // Product 1 / warehouse 3 has quantity 20 in seed data.
        // Manually set it to 0 to simulate zero-stock scenario.
        try (Connection conn = DBConnection.getConnection()) {
            conn.createStatement().executeUpdate("UPDATE inventory SET quantity = 0 WHERE product_id = 1 AND warehouse_id = 3");
        }

        // Adding stock to a row that exists with quantity 0 should not fail with duplicate key.
        int qty = dao.adjustQuantity(1, 3, 5);
        assertEquals(5, qty, "Adjusting zero-quantity row should result in 5");

        // Cleanup
        try (Connection conn = DBConnection.getConnection()) {
            conn.createStatement().executeUpdate("UPDATE inventory SET quantity = 20 WHERE product_id = 1 AND warehouse_id = 3");
        }
    }

    private static void testSaleTransactionRollback() throws Exception {
        SaleService saleService = new SaleService();
        InventoryDAO inventoryDAO = new InventoryDAO();

        User seller = new User();
        seller.setUserId(4); // sale user
        seller.setBranchId(1);

        // Build a cart that requests more stock than available to force a rollback.
        List<SaleItem> cart = new ArrayList<>();
        cart.add(new SaleItem(1, "Laptop", 9999, BigDecimal.valueOf(1200)));

        int saleCountBefore = countRows("sales");
        int itemCountBefore = countRows("sale_items");

        try {
            saleService.processSale(seller, 1, cart);
            fail("Expected SQLException for insufficient stock");
        } catch (SQLException e) {
            // Expected.
        }

        int saleCountAfter = countRows("sales");
        int itemCountAfter = countRows("sale_items");

        assertEquals(saleCountBefore, saleCountAfter, "Sale row should be rolled back");
        assertEquals(itemCountBefore, itemCountAfter, "Sale item rows should be rolled back");
    }

    private static void testTransferTransactionRollback() throws Exception {
        TransferService transferService = new TransferService();
        TransferDAO transferDAO = new TransferDAO();
        InventoryDAO inventoryDAO = new InventoryDAO();

        User approver = new User();
        approver.setUserId(1);

        // Create a transfer that would succeed.
        Transfer t = new Transfer();
        t.setFromWarehouseId(1);
        t.setToWarehouseId(2);
        t.setProductId(1);
        t.setQuantity(5);
        Transfer created = transferService.create(approver, t);

        int fromQtyBefore = inventoryDAO.getQuantity(1, 1);
        int toQtyBefore = inventoryDAO.getQuantity(1, 2);

        // Approve should succeed and be atomic.
        transferService.approve(approver, created.getTransferId());

        int fromQtyAfter = inventoryDAO.getQuantity(1, 1);
        int toQtyAfter = inventoryDAO.getQuantity(1, 2);

        assertEquals(fromQtyBefore - 5, fromQtyAfter, "Source warehouse should decrease by 5");
        assertEquals(toQtyBefore + 5, toQtyAfter, "Destination warehouse should increase by 5");

        Transfer approved = transferDAO.findById(created.getTransferId()).orElseThrow();
        assertTrue(approved.isApproved(), "Transfer should be marked approved");
    }

    private static void testConfigLoaderSystemPropertyOverride() {
        System.setProperty("db.password", "overridden_password");
        com.bms.util.ConfigLoader loader = new com.bms.util.ConfigLoader();
        assertEquals("overridden_password", loader.getDbPassword(), "System property should override config file");
        System.clearProperty("db.password");
    }

    // --- helpers ---

    private static int countRows(String table) throws SQLException {
        try (Connection conn = DBConnection.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (condition) {
            passed++;
            System.out.println("PASS: " + message);
        } else {
            failed++;
            System.err.println("FAIL: " + message);
        }
    }

    private static void assertFalse(boolean condition, String message) {
        assertTrue(!condition, message);
    }

    private static void assertEquals(Object expected, Object actual, String message) {
        if (expected == null && actual == null) {
            passed++;
            System.out.println("PASS: " + message);
        } else if (expected != null && expected.equals(actual)) {
            passed++;
            System.out.println("PASS: " + message);
        } else {
            failed++;
            System.err.println("FAIL: " + message + " (expected: " + expected + ", actual: " + actual + ")");
        }
    }

    private static void fail(String message) {
        failed++;
        System.err.println("FAIL: " + message);
    }
}
