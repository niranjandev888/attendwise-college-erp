// ================= 1. IMPORTS AND APPLICATION CONFIGURATION =================
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.security.SecureRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AttendanceServer {
    private static final double CAMPUS_LAT = 28.8030;
    private static final double CAMPUS_LNG = 79.0250;
    private static final double MAX_RADIUS_METERS = 100.0;
    // Set this to false before live college deployment to enforce the 100-meter GPS boundary.
    private static final boolean BYPASS_GEO_FOR_LOCAL_TESTING = true;
    private static final Path STUDENTS_FILE = Path.of("students.csv");
    private static final Path TEACHERS_FILE = Path.of("teachers.csv");
    private static final Path ATTENDANCE_FILE = Path.of("attendance_history.csv");
    private static final Path TEACHER_ATTENDANCE_FILE = Path.of("teacher_attendance.csv");
    private static final Path LEAVES_FILE = Path.of("leaves.csv");
    private static final Path LEGACY_FILE = Path.of("data.csv");
    private static final DateTimeFormatter LOGIN_TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final String[] BRANCHES = {
        "Computer Science and Engineering",
        "Electrical Engineering",
        "Electrical (I.C.)",
        "Electronics Engineering",
        "Industrial Control"
    };

    private static final Map<String, Student> students = new LinkedHashMap<>();
    private static final List<Teacher> teachers = new ArrayList<>();
    private static final List<TeacherAttendance> teacherAttendance = new ArrayList<>();
    private static final List<LeaveApplication> leaveApplications = new ArrayList<>();
    private static final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private static final SecureRandom dailyCodeRandom = new SecureRandom();

    // ================= 2. SERVER STARTUP AND API ROUTES =================
    // Load CSV records before accepting browser requests.
    public static void main(String[] args) throws IOException {
        loadTeachers();
        loadStudentsAndAttendance();
        loadTeacherAttendance();
        loadLeaves();

        String portEnvironment = System.getenv("PORT");
        int serverPort = portEnvironment == null
            ? 8080
            : Integer.parseInt(portEnvironment);
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", serverPort), 0);
        server.createContext("/api/login", AttendanceServer::handleLogin);
        server.createContext("/api/me", AttendanceServer::handleMe);
        server.createContext("/api/logout", AttendanceServer::handleLogout);
        server.createContext("/api/students", AttendanceServer::handleStudents);
        server.createContext("/api/teachers", AttendanceServer::handleTeachers);
        server.createContext("/api/attendance", AttendanceServer::handleAttendance);
        server.createContext("/api/student-attendance", AttendanceServer::handleStudentAttendance);
        server.createContext("/api/teacher-attendance", AttendanceServer::handleTeacherAttendance);
        server.createContext("/api/teacher-checkin", AttendanceServer::handleTeacherCheckIn);
        server.createContext("/api/leaves", AttendanceServer::handleLeaves);
        server.createContext("/api/calendar", AttendanceServer::handleCalendar);
        server.createContext("/", AttendanceServer::handleStaticFiles);
        server.setExecutor(null);
        server.start();
        System.out.println("Attendwise College Attendance ERP running at http://localhost:" + serverPort);
        System.out.println("Student data: " + STUDENTS_FILE.toAbsolutePath());
        System.out.println("Teacher data: " + TEACHERS_FILE.toAbsolutePath());
        System.out.println("Attendance history: " + ATTENDANCE_FILE.toAbsolutePath());
        System.out.println("Teacher attendance: " + TEACHER_ATTENDANCE_FILE.toAbsolutePath());
        System.out.println("Leave applications: " + LEAVES_FILE.toAbsolutePath());
    }

    // ================= 3. LOGIN AND SESSION VALIDATION =================
    // Validate credentials for the selected account type and create a bearer session.
    private static synchronized void handleLogin(HttpExchange exchange) throws IOException {
        if (!"/api/login".equals(exchange.getRequestURI().getPath())) {
            sendJson(exchange, 404, errorJson("Not found"));
            return;
        }
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "POST");
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }

        Map<String, String> fields;
        try {
            fields = readJsonFields(exchange);
        } catch (IllegalArgumentException exception) {
            sendJson(exchange, 400, errorJson("Invalid JSON request"));
            return;
        }

        String role = cleanField(fields.get("role"));
        String name = cleanField(fields.get("name"));
        String password = fields.get("password");
        String identifier = cleanField(fields.get("identifier"));
        Session session = null;

        if ("admin".equalsIgnoreCase(role)) {
            if (name != null && isAdminName(name) && "admin123".equals(password)) {
                session = new Session(UUID.randomUUID().toString(), name, "admin", name,
                        "", "", "", "");
            }
        } else if ("teacher".equalsIgnoreCase(role)) {
            Teacher teacher = findTeacher(name);
            if (teacher != null && teacher.branchCode.equalsIgnoreCase(password == null ? "" : password.trim())) {
                session = new Session(UUID.randomUUID().toString(), teacher.loginId, "teacher",
                        teacher.teacherName, teacher.branch, teacher.branchCode, teacher.loginId, "");
            }
        } else if ("student".equalsIgnoreCase(role)) {
            Student student = findStudentByNameAndIdentifier(name, identifier);
            if (student != null) {
                session = new Session(UUID.randomUUID().toString(), student.rollNo, "student",
                        student.name, student.branch, "", "", student.enrollmentNo);
            }
        }

        if (session == null) {
            sendJson(exchange, 401, errorJson("Invalid name or credentials."));
            return;
        }
        if (!"admin".equals(session.role)) {
            String locationError = campusLocationError(fields);
            if (locationError != null) {
                sendJson(exchange, 403, errorJson(locationError));
                return;
            }
        }
        if ("teacher".equals(session.role)) {
            Teacher teacher = findTeacher(session.loginId);
            try {
                TeacherAttendance record = recordTeacherAttendance(teacher);
                session.dailyCode = record.dailyCode;
            } catch (IOException exception) {
                sendJson(exchange, 500, errorJson("Could not save teacher attendance."));
                return;
            }
        }
        sessions.put(session.token, session);
        sendJson(exchange, 200, session.toLoginJson());
    }

    // Return the authenticated user's profile to the browser.
    private static void handleMe(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET");
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        Session session = authenticatedSession(exchange);
        if (session == null) {
            sendJson(exchange, 401, errorJson("Please sign in to continue."));
            return;
        }
        sendJson(exchange, 200, session.toJson());
    }

    // Revoke the current bearer session.
    private static void handleLogout(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "POST");
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        Session session = authenticatedSession(exchange);
        if (session == null) {
            sendJson(exchange, 401, errorJson("Please sign in to continue."));
            return;
        }
        sessions.remove(session.token);
        sendJson(exchange, 200, "{\"ok\":true}");
    }

    // Find the session attached to a valid Authorization bearer header.
    private static Session authenticatedSession(HttpExchange exchange) {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return null;
        }
        return sessions.get(authorization.substring("Bearer ".length()).trim());
    }

    // ================= 4. STUDENT DIRECTORY AND CRUD =================
    // Return permitted students or create/remove a student with branch-level authorization.
    private static synchronized void handleStudents(HttpExchange exchange) throws IOException {
        Session session = authenticatedSession(exchange);
        if (session == null) {
            sendJson(exchange, 401, errorJson("Please sign in to continue."));
            return;
        }

        String method = exchange.getRequestMethod();
        if ("GET".equals(method)) {
            List<String> result = new ArrayList<>();
            String requestedBranch = queryParameter(exchange, "branch");
            if ("student".equals(session.role)) {
                Student student = students.get(session.username);
                if (student == null) {
                    sendJson(exchange, 404, errorJson("Student not found."));
                    return;
                }
                result.add(student.toJson());
            } else {
                if ("teacher".equals(session.role) && requestedBranch != null
                        && !session.branch.equals(requestedBranch)) {
                    sendJson(exchange, 403, errorJson("Teachers can view only their assigned branch."));
                    return;
                }
                String branchFilter = "teacher".equals(session.role) ? session.branch : requestedBranch;
                for (Student student : students.values()) {
                    if (branchFilter == null || student.branch.equals(branchFilter)) {
                        result.add(student.toJson());
                    }
                }
            }
            sendJson(exchange, 200, "[" + String.join(",", result) + "]");
            return;
        }

        if ("POST".equals(method)) {
            if (!canManageStudents(session)) {
                sendJson(exchange, 403, errorJson("Only administrators and branch teachers can add students."));
                return;
            }
            Map<String, String> fields;
            try {
                fields = readJsonFields(exchange);
            } catch (IllegalArgumentException exception) {
                sendJson(exchange, 400, errorJson("Invalid JSON request"));
                return;
            }
            String rollNo = normalizeIdentifier(fields.get("rollNo"));
            String enrollmentNo = normalizeIdentifier(fields.get("enrollmentNo"));
            String name = cleanField(fields.get("name"));
            String branch = normalizeBranch(fields.get("branch"));
            if (rollNo == null || enrollmentNo == null || name == null || branch == null) {
                sendJson(exchange, 400, errorJson("Name, roll number, enrollment number, and a valid branch are required."));
                return;
            }
            if ("teacher".equals(session.role) && !session.branch.equals(branch)) {
                sendJson(exchange, 403, errorJson("Teachers can add students only to their assigned branch."));
                return;
            }
            if (hasStudentIdentifier(rollNo, enrollmentNo)) {
                sendJson(exchange, 409, errorJson("That roll number or enrollment number already exists."));
                return;
            }

            Student student = new Student(rollNo, enrollmentNo, name, branch);
            students.put(rollNo, student);
            try {
                saveAllData();
            } catch (IOException exception) {
                students.remove(rollNo);
                sendJson(exchange, 500, errorJson("Could not save student data."));
                return;
            }
            sendJson(exchange, 201, student.toJson());
            return;
        }

        if ("DELETE".equals(method)) {
            if (!canManageStudents(session)) {
                sendJson(exchange, 403, errorJson("Only administrators and branch teachers can remove students."));
                return;
            }
            String rollNo = normalizeIdentifier(queryParameter(exchange, "rollNo"));
            Student removed = rollNo == null ? null : students.get(rollNo);
            if (removed == null) {
                sendJson(exchange, 404, errorJson("Student not found."));
                return;
            }
            if ("teacher".equals(session.role) && !session.branch.equals(removed.branch)) {
                sendJson(exchange, 403, errorJson("Teachers can remove students only from their assigned branch."));
                return;
            }
            students.remove(rollNo);
            try {
                saveAllData();
            } catch (IOException exception) {
                students.put(rollNo, removed);
                sendJson(exchange, 500, errorJson("Could not save student changes."));
                return;
            }
            sendJson(exchange, 200, "{\"ok\":true}");
            return;
        }

        exchange.getResponseHeaders().set("Allow", "GET, POST, DELETE");
        sendJson(exchange, 405, errorJson("Method not allowed"));
    }

    // Check whether the session may add or remove a student.
    private static boolean canManageStudents(Session session) {
        return "admin".equals(session.role) || "teacher".equals(session.role);
    }

    // ================= 5. TEACHER DIRECTORY AND ATTENDANCE =================
    // Return the complete teacher directory to admins and only the assigned teacher to teachers.
    private static void handleTeachers(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET");
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        Session session = authenticatedSession(exchange);
        if (session == null) {
            sendJson(exchange, 401, errorJson("Please sign in to continue."));
            return;
        }
        String requestedBranch = queryParameter(exchange, "branch");
        if (("teacher".equals(session.role) || "student".equals(session.role))
                && requestedBranch != null
                && !session.branch.equals(requestedBranch)) {
            sendJson(exchange, 403, errorJson("You can view only your assigned branch."));
            return;
        }
        String branchFilter = "teacher".equals(session.role) || "student".equals(session.role)
                ? session.branch : requestedBranch;
        List<String> result = new ArrayList<>();
        for (Teacher teacher : teachers) {
            if (branchFilter == null || teacher.branch.equals(branchFilter)) {
                result.add(teacher.toJson());
            }
        }
        sendJson(exchange, 200, "[" + String.join(",", result) + "]");
    }

    // Read attendance records or let staff record attendance for their authorized students.
    private static synchronized void handleAttendance(HttpExchange exchange) throws IOException {
        Session session = authenticatedSession(exchange);
        if (session == null) {
            sendJson(exchange, 401, errorJson("Please sign in to continue."));
            return;
        }
        if ("GET".equals(exchange.getRequestMethod())) {
            List<String> records = new ArrayList<>();
            String today = LocalDate.now().toString();
            for (Student student : students.values()) {
                boolean canView = "admin".equals(session.role)
                        || ("teacher".equals(session.role) && session.branch.equals(student.branch))
                        || ("student".equals(session.role) && session.username.equals(student.rollNo));
                Boolean present = student.attendance.get(today);
                if (canView && present != null) {
                    records.add("{\"rollNo\":" + jsonString(student.rollNo)
                            + ",\"status\":" + jsonString(present ? "present" : "absent") + "}");
                }
            }
            sendJson(exchange, 200, "{\"date\":" + jsonString(today) + ",\"records\":["
                    + String.join(",", records) + "]}");
            return;
        }

        if ("POST".equals(exchange.getRequestMethod())) {
            if (!canManageStudents(session)) {
                sendJson(exchange, 403, errorJson("Only administrators and branch teachers can mark attendance."));
                return;
            }
            Map<String, String> fields;
            try {
                fields = readJsonFields(exchange);
            } catch (IllegalArgumentException exception) {
                sendJson(exchange, 400, errorJson("Invalid JSON request"));
                return;
            }
            if ("teacher".equals(session.role)) {
                String locationError = campusLocationError(fields);
                if (locationError != null) {
                    sendJson(exchange, 403, errorJson(locationError));
                    return;
                }
            }
            String rollNo = normalizeIdentifier(fields.get("rollNo"));
            String status = fields.get("status");
            if (rollNo == null || status == null
                    || !("present".equalsIgnoreCase(status) || "absent".equalsIgnoreCase(status))) {
                sendJson(exchange, 400, errorJson("A valid roll number and present/absent status are required."));
                return;
            }
            Student student = students.get(rollNo);
            if (student == null) {
                sendJson(exchange, 404, errorJson("Student not found."));
                return;
            }
            if ("teacher".equals(session.role) && !session.branch.equals(student.branch)) {
                sendJson(exchange, 403, errorJson("Teachers can mark attendance only for their assigned branch."));
                return;
            }

            String today = LocalDate.now().toString();
            Boolean previous = student.attendance.put(today, "present".equalsIgnoreCase(status));
            try {
                saveAllData();
            } catch (IOException exception) {
                if (previous == null) {
                    student.attendance.remove(today);
                } else {
                    student.attendance.put(today, previous);
                }
                sendJson(exchange, 500, errorJson("Could not save attendance data."));
                return;
            }
            sendJson(exchange, 200, "{\"rollNo\":" + jsonString(rollNo)
                    + ",\"date\":" + jsonString(today)
                    + ",\"status\":" + jsonString("present".equalsIgnoreCase(status) ? "present" : "absent") + "}");
            return;
        }

        exchange.getResponseHeaders().set("Allow", "GET, POST");
        sendJson(exchange, 405, errorJson("Method not allowed"));
    }

    // Let students mark their own attendance with today's branch code and a campus location check.
    private static synchronized void handleStudentAttendance(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "POST");
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        Session session = authenticatedSession(exchange);
        if (session == null) {
            sendJson(exchange, 401, errorJson("Please sign in to continue."));
            return;
        }
        if (!"student".equals(session.role)) {
            sendJson(exchange, 403, errorJson("Only students can submit self-attendance."));
            return;
        }

        Map<String, String> fields;
        try {
            fields = readJsonFields(exchange);
        } catch (IllegalArgumentException exception) {
            sendJson(exchange, 400, errorJson("Invalid JSON request"));
            return;
        }
        String locationError = campusLocationError(fields);
        if (locationError != null) {
            sendJson(exchange, 403, errorJson(locationError));
            return;
        }

        String dailyCode = cleanField(fields.get("dailyCode"));
        Student student = students.get(session.username);
        if (student == null) {
            sendJson(exchange, 404, errorJson("Student not found."));
            return;
        }
        String today = LocalDate.now().toString();
        if (student.attendance.containsKey(today)) {
            sendJson(exchange, 409, errorJson("Attendance has already been marked for today."));
            return;
        }
        if (!isValidBranchCode(student.branch, today, dailyCode)) {
            sendJson(exchange, 401, errorJson("Invalid daily branch code. Ask your assigned teacher for today's code."));
            return;
        }

        student.attendance.put(today, true);
        try {
            saveAllData();
        } catch (IOException exception) {
            student.attendance.remove(today);
            sendJson(exchange, 500, errorJson("Could not save student attendance."));
            return;
        }
        sendJson(exchange, 200, "{\"ok\":true,\"rollNo\":" + jsonString(student.rollNo)
                + ",\"date\":" + jsonString(today) + ",\"status\":\"present\"}");
    }

    // Return teacher check-in dates and times to staff, without exposing branch codes to the directory.
    private static synchronized void handleTeacherAttendance(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET");
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        Session session = authenticatedSession(exchange);
        if (session == null) {
            sendJson(exchange, 401, errorJson("Please sign in to continue."));
            return;
        }
        if (!"admin".equals(session.role) && !"teacher".equals(session.role)) {
            sendJson(exchange, 403, errorJson("Only staff can view teacher attendance."));
            return;
        }

        List<String> result = new ArrayList<>();
        for (TeacherAttendance record : teacherAttendance) {
            if ("admin".equals(session.role) || session.loginId.equals(record.teacherLoginId)) {
                result.add(record.toJson(false));
            }
        }
        sendJson(exchange, 200, "[" + String.join(",", result) + "]");
    }

    // Refresh a teacher's daily check-in and branch code after a session is resumed.
    private static synchronized void handleTeacherCheckIn(HttpExchange exchange) throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "POST");
            sendJson(exchange, 405, errorJson("Method not allowed"));
            return;
        }
        Session session = authenticatedSession(exchange);
        if (session == null) {
            sendJson(exchange, 401, errorJson("Please sign in to continue."));
            return;
        }
        if (!"teacher".equals(session.role)) {
            sendJson(exchange, 403, errorJson("Only teachers can check in here."));
            return;
        }

        Map<String, String> fields;
        try {
            fields = readJsonFields(exchange);
        } catch (IllegalArgumentException exception) {
            sendJson(exchange, 400, errorJson("Invalid JSON request"));
            return;
        }
        String locationError = campusLocationError(fields);
        if (locationError != null) {
            sendJson(exchange, 403, errorJson(locationError));
            return;
        }

        Teacher teacher = findTeacher(session.loginId);
        try {
            TeacherAttendance record = recordTeacherAttendance(teacher);
            session.dailyCode = record.dailyCode;
            sendJson(exchange, 200, record.toJson(true));
        } catch (IOException exception) {
            sendJson(exchange, 500, errorJson("Could not save teacher attendance."));
        }
    }

    // Let students submit leave requests and let only their branch teacher review them.
    private static synchronized void handleLeaves(HttpExchange exchange) throws IOException {
        Session session = authenticatedSession(exchange);
        if (session == null) {
            sendJson(exchange, 401, errorJson("Please sign in to continue."));
            return;
        }

        if ("GET".equals(exchange.getRequestMethod())) {
            if (!"student".equals(session.role) && !"teacher".equals(session.role)) {
                sendJson(exchange, 403, errorJson("Leave applications are available only to students and branch teachers."));
                return;
            }
            List<String> result = new ArrayList<>();
            for (LeaveApplication application : leaveApplications) {
                boolean canView = "student".equals(session.role)
                        ? session.username.equals(application.rollNo)
                        : session.branch.equals(application.branch);
                if (canView) {
                    result.add(application.toJson());
                }
            }
            sendJson(exchange, 200, "[" + String.join(",", result) + "]");
            return;
        }

        if ("POST".equals(exchange.getRequestMethod())) {
            if (!"student".equals(session.role)) {
                sendJson(exchange, 403, errorJson("Only students can submit leave applications."));
                return;
            }
            Map<String, String> fields;
            try {
                fields = readJsonFields(exchange);
            } catch (IllegalArgumentException exception) {
                sendJson(exchange, 400, errorJson("Invalid JSON request"));
                return;
            }
            String fromValue = cleanField(fields.get("fromDate"));
            String toValue = cleanField(fields.get("toDate"));
            String reason = cleanReason(fields.get("reason"));
            LocalDate fromDate;
            LocalDate toDate;
            try {
                fromDate = fromValue == null ? null : LocalDate.parse(fromValue);
                toDate = toValue == null ? null : LocalDate.parse(toValue);
            } catch (java.time.format.DateTimeParseException exception) {
                sendJson(exchange, 400, errorJson("Enter valid leave start and end dates."));
                return;
            }
            if (fromDate == null || toDate == null || reason == null) {
                sendJson(exchange, 400, errorJson("Leave dates and a reason are required."));
                return;
            }
            if (toDate.isBefore(fromDate)) {
                sendJson(exchange, 400, errorJson("The leave end date cannot be before the start date."));
                return;
            }
            Student student = students.get(session.username);
            if (student == null) {
                sendJson(exchange, 404, errorJson("Student profile could not be found."));
                return;
            }

            LeaveApplication application = new LeaveApplication(UUID.randomUUID().toString(),
                    student.rollNo, student.name, student.enrollmentNo, student.branch,
                    fromDate.toString(), toDate.toString(), reason, "Pending",
                    LocalDateTime.now().toString(), "");
            leaveApplications.add(application);
            try {
                saveLeaves();
            } catch (IOException exception) {
                leaveApplications.remove(application);
                sendJson(exchange, 500, errorJson("Could not save the leave application."));
                return;
            }
            sendJson(exchange, 201, application.toJson());
            return;
        }

        if ("PUT".equals(exchange.getRequestMethod())) {
            if (!"teacher".equals(session.role)) {
                sendJson(exchange, 403, errorJson("Only the student's branch teacher can review a leave application."));
                return;
            }
            String leaveId = queryParameter(exchange, "leaveId");
            Map<String, String> fields;
            try {
                fields = readJsonFields(exchange);
            } catch (IllegalArgumentException exception) {
                sendJson(exchange, 400, errorJson("Invalid JSON request"));
                return;
            }
            String decision = cleanField(fields.get("status"));
            if (!"Approved".equals(decision) && !"Rejected".equals(decision)) {
                sendJson(exchange, 400, errorJson("Choose Approved or Rejected."));
                return;
            }
            LeaveApplication application = findLeaveApplication(leaveId);
            if (application == null) {
                sendJson(exchange, 404, errorJson("Leave application not found."));
                return;
            }
            if (!session.branch.equals(application.branch)) {
                sendJson(exchange, 403, errorJson("You can review leave applications only for your assigned branch."));
                return;
            }
            if (!"Pending".equals(application.status)) {
                sendJson(exchange, 409, errorJson("This leave application has already been reviewed."));
                return;
            }

            String previousStatus = application.status;
            String previousReviewedAt = application.reviewedAt;
            application.status = decision;
            application.reviewedAt = LocalDateTime.now().toString();
            try {
                saveLeaves();
            } catch (IOException exception) {
                application.status = previousStatus;
                application.reviewedAt = previousReviewedAt;
                sendJson(exchange, 500, errorJson("Could not save the leave decision."));
                return;
            }
            sendJson(exchange, 200, application.toJson());
            return;
        }

        exchange.getResponseHeaders().set("Allow", "GET, POST, PUT");
        sendJson(exchange, 405, errorJson("Method not allowed"));
    }

    // Find a leave request by its generated ID.
    private static LeaveApplication findLeaveApplication(String leaveId) {
        if (leaveId == null) {
            return null;
        }
        for (LeaveApplication application : leaveApplications) {
            if (application.leaveId.equals(leaveId)) {
                return application;
            }
        }
        return null;
    }

    // Return the admin's attendance history using the selected branch and date filters.
    private static synchronized void handleCalendar(HttpExchange exchange) throws IOException {
        Session session = authenticatedSession(exchange);
        if (session == null) {
            sendJson(exchange, 401, errorJson("Please sign in to continue."));
            return;
        }
        if (!"admin".equals(session.role)) {
            sendJson(exchange, 403, errorJson("Only administrators can view the attendance calendar."));
            return;
        }

        if ("GET".equals(exchange.getRequestMethod())) {
            LocalDate today = LocalDate.now();
            LocalDate oldestAllowedDate = today.minusMonths(6);
            String fromValue = queryParameter(exchange, "from");
            String toValue = queryParameter(exchange, "to");
            String branchValue = queryParameter(exchange, "branch");
            LocalDate fromDate;
            LocalDate toDate;
            try {
                fromDate = fromValue == null || fromValue.isBlank()
                        ? oldestAllowedDate : LocalDate.parse(fromValue);
                toDate = toValue == null || toValue.isBlank()
                        ? today : LocalDate.parse(toValue);
            } catch (java.time.format.DateTimeParseException exception) {
                sendJson(exchange, 400, errorJson("Enter valid calendar start and end dates."));
                return;
            }
            if (fromDate.isBefore(oldestAllowedDate) || toDate.isAfter(today) || toDate.isBefore(fromDate)) {
                sendJson(exchange, 400, errorJson("Calendar filters must stay within the last six months."));
                return;
            }
            String branchFilter = null;
            if (branchValue != null && !branchValue.isBlank()) {
                branchFilter = normalizeBranch(branchValue);
                if (branchFilter == null) {
                    sendJson(exchange, 400, errorJson("Choose a valid college branch."));
                    return;
                }
            }

            List<CalendarEntry> entries = new ArrayList<>();
            for (Student student : students.values()) {
                if (branchFilter == null || branchFilter.equals(student.branch)) {
                    for (Map.Entry<String, Boolean> attendanceRecord : student.attendance.entrySet()) {
                        LocalDate attendanceDate = LocalDate.parse(attendanceRecord.getKey());
                        if (!attendanceDate.isBefore(fromDate) && !attendanceDate.isAfter(toDate)) {
                            entries.add(new CalendarEntry(student, attendanceDate.toString(),
                                    attendanceRecord.getValue() ? "present" : "absent"));
                        }
                    }
                }
            }
            entries.sort((first, second) -> second.date.compareTo(first.date));
            List<String> result = new ArrayList<>();
            for (CalendarEntry entry : entries) {
                result.add(entry.toJson());
            }
            sendJson(exchange, 200, "{\"fromDate\":" + jsonString(fromDate.toString())
                    + ",\"toDate\":" + jsonString(toDate.toString())
                    + ",\"records\":[" + String.join(",", result) + "]}");
            return;
        }

        if ("DELETE".equals(exchange.getRequestMethod())) {
            LocalDate cutoffDate = LocalDate.now().minusMonths(6);
            Map<Student, Map<String, Boolean>> studentHistoryBackup = new LinkedHashMap<>();
            List<TeacherAttendance> teacherHistoryBackup = new ArrayList<>(teacherAttendance);
            int deletedStudentRecords = 0;
            int deletedTeacherRecords = 0;
            for (Student student : students.values()) {
                studentHistoryBackup.put(student, new LinkedHashMap<>(student.attendance));
                Iterator<Map.Entry<String, Boolean>> records = student.attendance.entrySet().iterator();
                while (records.hasNext()) {
                    Map.Entry<String, Boolean> record = records.next();
                    if (LocalDate.parse(record.getKey()).isBefore(cutoffDate)) {
                        records.remove();
                        deletedStudentRecords++;
                    }
                }
            }
            Iterator<TeacherAttendance> teacherRecords = teacherAttendance.iterator();
            while (teacherRecords.hasNext()) {
                TeacherAttendance record = teacherRecords.next();
                if (LocalDate.parse(record.attendanceDate).isBefore(cutoffDate)) {
                    teacherRecords.remove();
                    deletedTeacherRecords++;
                }
            }
            try {
                saveAllData();
                saveTeacherAttendance();
            } catch (IOException exception) {
                for (Map.Entry<Student, Map<String, Boolean>> backup : studentHistoryBackup.entrySet()) {
                    backup.getKey().attendance.clear();
                    backup.getKey().attendance.putAll(backup.getValue());
                }
                teacherAttendance.clear();
                teacherAttendance.addAll(teacherHistoryBackup);
                sendJson(exchange, 500, errorJson("Could not save attendance cleanup."));
                return;
            }
            sendJson(exchange, 200, "{\"cutoffDate\":" + jsonString(cutoffDate.toString())
                    + ",\"deletedStudentRecords\":" + deletedStudentRecords
                    + ",\"deletedTeacherRecords\":" + deletedTeacherRecords + "}");
            return;
        }

        exchange.getResponseHeaders().set("Allow", "GET, DELETE");
        sendJson(exchange, 405, errorJson("Method not allowed"));
    }

    // ================= 6. CSV LOAD, MIGRATION, AND PERSISTENCE =================
    // Load teacher profiles or create the five initial branch assignments.
    private static void loadTeachers() throws IOException {
        if (!Files.exists(TEACHERS_FILE) || Files.size(TEACHERS_FILE) == 0) {
            addDefaultTeachers();
            saveTeachers();
            return;
        }
        List<String> lines = Files.readAllLines(TEACHERS_FILE, StandardCharsets.UTF_8);
        for (int lineNumber = 1; lineNumber < lines.size(); lineNumber++) {
            List<String> columns = parseCsvLine(lines.get(lineNumber));
            if (columns.size() != 4) {
                throw new IOException("Invalid teachers.csv row at line " + (lineNumber + 1));
            }
            Teacher teacher = new Teacher(cleanField(columns.get(0)), cleanField(columns.get(1)),
                    cleanField(columns.get(2)), normalizeBranch(columns.get(3)));
            if (teacher.teacherName == null || teacher.loginId == null || teacher.branchCode == null || teacher.branch == null) {
                throw new IOException("Invalid teacher record at line " + (lineNumber + 1));
            }
            teachers.add(teacher);
        }
        if (teachers.isEmpty()) {
            addDefaultTeachers();
            saveTeachers();
        }
    }

    // Load the new separated CSV files, migrating the previous data.csv format when needed.
    private static void loadStudentsAndAttendance() throws IOException {
        boolean studentsFileExists = Files.exists(STUDENTS_FILE) && Files.size(STUDENTS_FILE) > 0;
        boolean historyFileExists = Files.exists(ATTENDANCE_FILE) && Files.size(ATTENDANCE_FILE) > 0;

        if (studentsFileExists) {
            loadStudentsFile();
        } else if (Files.exists(LEGACY_FILE) && Files.size(LEGACY_FILE) > 0) {
            loadLegacyData();
        } else {
            addDefaultStudents();
        }

        if (historyFileExists) {
            loadAttendanceFile();
        }
        saveAllData();
    }

    // Read the new student identity file.
    private static void loadStudentsFile() throws IOException {
        List<String> lines = Files.readAllLines(STUDENTS_FILE, StandardCharsets.UTF_8);
        for (int lineNumber = 1; lineNumber < lines.size(); lineNumber++) {
            List<String> columns = parseCsvLine(lines.get(lineNumber));
            if (columns.size() != 4) {
                throw new IOException("Invalid students.csv row at line " + (lineNumber + 1));
            }
            String rollNo = normalizeIdentifier(columns.get(0));
            String enrollmentNo = normalizeIdentifier(columns.get(1));
            String name = cleanField(columns.get(2));
            String branch = normalizeBranch(columns.get(3));
            if (rollNo == null || enrollmentNo == null || name == null || branch == null) {
                throw new IOException("Invalid student record at line " + (lineNumber + 1));
            }
            if (students.containsKey(rollNo)) {
                throw new IOException("Duplicate student roll number at line " + (lineNumber + 1));
            }
            students.put(rollNo, new Student(rollNo, enrollmentNo, name, branch));
        }
    }

    // Convert the former combined roster-and-attendance CSV into the separated data model.
    private static void loadLegacyData() throws IOException {
        List<String> lines = Files.readAllLines(LEGACY_FILE, StandardCharsets.UTF_8);
        for (int lineNumber = 1; lineNumber < lines.size(); lineNumber++) {
            List<String> columns = parseCsvLine(lines.get(lineNumber));
            if (columns.size() != 5) {
                throw new IOException("Invalid data.csv row at line " + (lineNumber + 1));
            }
            String rollNo = normalizeIdentifier(columns.get(0));
            String name = cleanField(columns.get(1));
            String branch = normalizeBranch(columns.get(2));
            if (rollNo == null || name == null || branch == null) {
                throw new IOException("Invalid legacy student record at line " + (lineNumber + 1));
            }
            Student student = students.get(rollNo);
            if (student == null) {
                student = new Student(rollNo, "ENR-" + rollNo, name, branch);
                students.put(rollNo, student);
            }
            if (!columns.get(3).isBlank()) {
                String status = columns.get(4);
                if (!"present".equals(status) && !"absent".equals(status)) {
                    throw new IOException("Invalid attendance status at line " + (lineNumber + 1));
                }
                student.attendance.put(columns.get(3), "present".equals(status));
            }
        }
    }

    // Load attendance history into the matching student records.
    private static void loadAttendanceFile() throws IOException {
        List<String> lines = Files.readAllLines(ATTENDANCE_FILE, StandardCharsets.UTF_8);
        for (int lineNumber = 1; lineNumber < lines.size(); lineNumber++) {
            List<String> columns = parseCsvLine(lines.get(lineNumber));
            if (columns.size() != 3) {
                throw new IOException("Invalid attendance_history.csv row at line " + (lineNumber + 1));
            }
            String rollNo = normalizeIdentifier(columns.get(0));
            String date = cleanField(columns.get(1));
            String status = columns.get(2);
            Student student = rollNo == null ? null : students.get(rollNo);
            if (student == null || date == null || (!"present".equals(status) && !"absent".equals(status))) {
                throw new IOException("Invalid attendance record at line " + (lineNumber + 1));
            }
            student.attendance.put(date, "present".equals(status));
        }
    }

    // Load persisted teacher check-ins, or create an empty check-in CSV on first startup.
    private static void loadTeacherAttendance() throws IOException {
        if (!Files.exists(TEACHER_ATTENDANCE_FILE) || Files.size(TEACHER_ATTENDANCE_FILE) == 0) {
            saveTeacherAttendance();
            return;
        }
        List<String> lines = Files.readAllLines(TEACHER_ATTENDANCE_FILE, StandardCharsets.UTF_8);
        for (int lineNumber = 1; lineNumber < lines.size(); lineNumber++) {
            List<String> columns = parseCsvLine(lines.get(lineNumber));
            if (columns.size() != 6) {
                throw new IOException("Invalid teacher_attendance.csv row at line " + (lineNumber + 1));
            }
            TeacherAttendance record = new TeacherAttendance(
                    cleanField(columns.get(0)),
                    cleanField(columns.get(1)),
                    normalizeBranch(columns.get(2)),
                    cleanField(columns.get(3)),
                    cleanField(columns.get(4)),
                    cleanField(columns.get(5)));
            if (record.teacherLoginId == null || record.teacherName == null || record.branch == null
                    || record.attendanceDate == null || record.loginTime == null || record.dailyCode == null) {
                throw new IOException("Invalid teacher attendance at line " + (lineNumber + 1));
            }
            teacherAttendance.add(record);
        }
    }

    // Load persisted student leave requests or create a new leave CSV.
    private static void loadLeaves() throws IOException {
        if (!Files.exists(LEAVES_FILE) || Files.size(LEAVES_FILE) == 0) {
            saveLeaves();
            return;
        }
        List<String> lines = Files.readAllLines(LEAVES_FILE, StandardCharsets.UTF_8);
        for (int lineNumber = 1; lineNumber < lines.size(); lineNumber++) {
            List<String> columns = parseCsvLine(lines.get(lineNumber));
            if (columns.size() != 11) {
                throw new IOException("Invalid leaves.csv row at line " + (lineNumber + 1));
            }
            LeaveApplication application = new LeaveApplication(
                    cleanField(columns.get(0)),
                    normalizeIdentifier(columns.get(1)),
                    cleanField(columns.get(2)),
                    normalizeIdentifier(columns.get(3)),
                    normalizeBranch(columns.get(4)),
                    cleanField(columns.get(5)),
                    cleanField(columns.get(6)),
                    cleanReason(columns.get(7)),
                    cleanField(columns.get(8)),
                    cleanField(columns.get(9)),
                    columns.get(10).isBlank() ? "" : cleanField(columns.get(10)));
            if (application.leaveId == null || application.rollNo == null || application.studentName == null
                    || application.enrollmentNo == null || application.branch == null
                    || application.fromDate == null || application.toDate == null || application.reason == null
                    || application.status == null || application.submittedAt == null
                    || !isValidLeaveStatus(application.status)) {
                throw new IOException("Invalid leave application at line " + (lineNumber + 1));
            }
            leaveApplications.add(application);
        }
    }

    // Save student, teacher, and attendance data using temporary files before replacing CSVs.
    private static void saveAllData() throws IOException {
        writeCsvFile(STUDENTS_FILE, buildStudentRows());
        writeCsvFile(ATTENDANCE_FILE, buildAttendanceRows());
    }

    // Save daily teacher check-ins and their current branch codes.
    private static void saveTeacherAttendance() throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("teacherLoginId,teacherName,branch,date,loginTime,dailyCode");
        for (TeacherAttendance record : teacherAttendance) {
            lines.add(csvRow(record.teacherLoginId, record.teacherName, record.branch,
                    record.attendanceDate, record.loginTime, record.dailyCode));
        }
        writeCsvFile(TEACHER_ATTENDANCE_FILE, lines);
    }

    // Save submitted leave requests and teacher decisions immediately to CSV.
    private static void saveLeaves() throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("leaveId,rollNo,studentName,enrollmentNo,branch,fromDate,toDate,reason,status,submittedAt,reviewedAt");
        for (LeaveApplication application : leaveApplications) {
            lines.add(csvRow(application.leaveId, application.rollNo, application.studentName,
                    application.enrollmentNo, application.branch, application.fromDate, application.toDate,
                    application.reason, application.status, application.submittedAt, application.reviewedAt));
        }
        writeCsvFile(LEAVES_FILE, lines);
    }

    // Save the current teacher directory.
    private static void saveTeachers() throws IOException {
        List<String> lines = new ArrayList<>();
        lines.add("teacherName,loginId,branchCode,branch");
        for (Teacher teacher : teachers) {
            lines.add(csvRow(teacher.teacherName, teacher.loginId, teacher.branchCode, teacher.branch));
        }
        writeCsvFile(TEACHERS_FILE, lines);
    }

    // Build student rows without attendance columns.
    private static List<String> buildStudentRows() {
        List<String> lines = new ArrayList<>();
        lines.add("rollNo,enrollmentNo,name,branch");
        for (Student student : students.values()) {
            lines.add(csvRow(student.rollNo, student.enrollmentNo, student.name, student.branch));
        }
        return lines;
    }

    // Build a separate attendance record for every student and date.
    private static List<String> buildAttendanceRows() {
        List<String> lines = new ArrayList<>();
        lines.add("rollNo,date,status");
        for (Student student : students.values()) {
            for (Map.Entry<String, Boolean> record : student.attendance.entrySet()) {
                lines.add(csvRow(student.rollNo, record.getKey(), record.getValue() ? "present" : "absent"));
            }
        }
        return lines;
    }

    // Replace a CSV file only after its full new contents have been written.
    private static void writeCsvFile(Path file, List<String> lines) throws IOException {
        Path temporaryFile = Path.of(file.toString() + ".tmp");
        Files.write(temporaryFile, lines, StandardCharsets.UTF_8);
        try {
            Files.move(temporaryFile, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException exception) {
            Files.move(temporaryFile, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // Provide five usable sample profiles when no teacher CSV exists.
    private static void addDefaultTeachers() {
        teachers.add(new Teacher("Asha Sharma", "teacher.cse", "CSE355", BRANCHES[0]));
        teachers.add(new Teacher("Ravi Kumar", "teacher.el", "EL356", BRANCHES[1]));
        teachers.add(new Teacher("Meena Patel", "teacher.elic", "ELIC357", BRANCHES[2]));
        teachers.add(new Teacher("Arjun Rao", "teacher.ee", "EE358", BRANCHES[3]));
        teachers.add(new Teacher("Sara Khan", "teacher.ic", "IC359", BRANCHES[4]));
    }

    // Seed one student in each branch so every branch page has a working example.
    private static void addDefaultStudents() {
        students.put("DCS001", new Student("DCS001", "ENR-DCS001", "Niranjan", BRANCHES[0]));
        students.put("CSE002", new Student("CSE002", "ENR-CSE002", "Sana Verma", BRANCHES[0]));
        students.put("CSE003", new Student("CSE003", "ENR-CSE003", "Rohan Mehta", BRANCHES[0]));
        students.put("CSE004", new Student("CSE004", "ENR-CSE004", "Ira Kapoor", BRANCHES[0]));
        students.put("CSE005", new Student("CSE005", "ENR-CSE005", "Dev Malhotra", BRANCHES[0]));
        students.put("EL001", new Student("EL001", "ENR-EL001", "Diya Patel", BRANCHES[1]));
        students.put("EL002", new Student("EL002", "ENR-EL002", "Ravi Kumar", BRANCHES[1]));
        students.put("EL003", new Student("EL003", "ENR-EL003", "Meera Joshi", BRANCHES[1]));
        students.put("EL004", new Student("EL004", "ENR-EL004", "Karan Singh", BRANCHES[1]));
        students.put("EL005", new Student("EL005", "ENR-EL005", "Nisha Rao", BRANCHES[1]));
        students.put("ELIC001", new Student("ELIC001", "ENR-ELIC001", "Kabir Mehta", BRANCHES[2]));
        students.put("ELIC002", new Student("ELIC002", "ENR-ELIC002", "Anika Joshi", BRANCHES[2]));
        students.put("ELIC003", new Student("ELIC003", "ENR-ELIC003", "Varun Das", BRANCHES[2]));
        students.put("ELIC004", new Student("ELIC004", "ENR-ELIC004", "Pooja Nair", BRANCHES[2]));
        students.put("ELIC005", new Student("ELIC005", "ENR-ELIC005", "Aditya Kapoor", BRANCHES[2]));
        students.put("EE001", new Student("EE001", "ENR-EE001", "Anaya Rao", BRANCHES[3]));
        students.put("EE002", new Student("EE002", "ENR-EE002", "Esha Menon", BRANCHES[3]));
        students.put("EE003", new Student("EE003", "ENR-EE003", "Dev Shah", BRANCHES[3]));
        students.put("EE004", new Student("EE004", "ENR-EE004", "Nisha Paul", BRANCHES[3]));
        students.put("EE005", new Student("EE005", "ENR-EE005", "Yash Bhat", BRANCHES[3]));
        students.put("IC001", new Student("IC001", "ENR-IC001", "Ishaan Khan", BRANCHES[4]));
        students.put("IC002", new Student("IC002", "ENR-IC002", "Aman Roy", BRANCHES[4]));
        students.put("IC003", new Student("IC003", "ENR-IC003", "Tara Bose", BRANCHES[4]));
        students.put("IC004", new Student("IC004", "ENR-IC004", "Vivek Reddy", BRANCHES[4]));
        students.put("IC005", new Student("IC005", "ENR-IC005", "Simran Kaur", BRANCHES[4]));
    }

    // ================= 7. BRANCH, IDENTITY, AND CSV HELPERS =================
    // Match a supported branch name while migrating earlier branch labels.
    private static String normalizeBranch(String value) {
        String cleaned = cleanField(value);
        if (cleaned == null) {
            return null;
        }
        String normalized = cleaned.toLowerCase(Locale.ROOT);
        if ("diploma cse".equals(normalized) || "computer science and engineering".equals(normalized)
                || "computer science & engineering".equals(normalized)) {
            return BRANCHES[0];
        }
        if ("diploma in electrical engineering".equals(normalized) || "electrical engineering".equals(normalized)) {
            return BRANCHES[1];
        }
        if ("electrical (i.c.)".equals(normalized) || "electrical ic".equals(normalized)) {
            return BRANCHES[2];
        }
        if ("electronics engineering".equals(normalized)) {
            return BRANCHES[3];
        }
        if ("industrial control".equals(normalized)) {
            return BRANCHES[4];
        }
        return null;
    }

    // Match an administrator/principal display name.
    private static boolean isAdminName(String name) {
        return "admin".equalsIgnoreCase(name.trim()) || "principal".equalsIgnoreCase(name.trim())
                || "admin / principal".equalsIgnoreCase(name.trim());
    }

    // Find a teacher using their full name or login ID.
    private static Teacher findTeacher(String name) {
        if (name == null) {
            return null;
        }
        for (Teacher teacher : teachers) {
            if (teacher.teacherName.equalsIgnoreCase(name.trim()) || teacher.loginId.equalsIgnoreCase(name.trim())) {
                return teacher;
            }
        }
        return null;
    }

    // Require both student name and roll/enrollment number to match.
    private static Student findStudentByNameAndIdentifier(String name, String identifier) {
        if (name == null || identifier == null) {
            return null;
        }
        String normalizedIdentifier = normalizeIdentifier(identifier);
        if (normalizedIdentifier == null) {
            return null;
        }
        for (Student student : students.values()) {
            boolean nameMatches = student.name.equalsIgnoreCase(name.trim());
            boolean identifierMatches = student.rollNo.equals(normalizedIdentifier)
                    || student.enrollmentNo.equals(normalizedIdentifier);
            if (nameMatches && identifierMatches) {
                return student;
            }
        }
        return null;
    }

    // Reject duplicate roll or enrollment numbers regardless of letter case.
    private static boolean hasStudentIdentifier(String rollNo, String enrollmentNo) {
        for (Student student : students.values()) {
            if (student.rollNo.equalsIgnoreCase(rollNo)
                    || student.enrollmentNo.equalsIgnoreCase(enrollmentNo)) {
                return true;
            }
        }
        return false;
    }

    // Create one stable daily check-in and branch code for each teacher.
    private static TeacherAttendance recordTeacherAttendance(Teacher teacher) throws IOException {
        if (teacher == null) {
            throw new IOException("Teacher profile could not be found.");
        }
        String today = LocalDate.now().toString();
        for (TeacherAttendance record : teacherAttendance) {
            if (record.teacherLoginId.equals(teacher.loginId) && record.attendanceDate.equals(today)) {
                return record;
            }
        }

        String dailyCode = generateDailyBranchCode(teacher, today);
        String loginTime = LocalDateTime.now().format(LOGIN_TIME_FORMAT);
        TeacherAttendance newRecord = new TeacherAttendance(teacher.loginId, teacher.teacherName,
                teacher.branch, today, loginTime, dailyCode);
        teacherAttendance.add(newRecord);
        try {
            saveTeacherAttendance();
        } catch (IOException exception) {
            teacherAttendance.remove(newRecord);
            throw exception;
        }
        return newRecord;
    }

    // Generate a unique six-digit code that differs from the same teacher's previous daily code.
    private static String generateDailyBranchCode(Teacher teacher, String today) {
        String previousCode = "";
        String previousDate = "";
        for (TeacherAttendance record : teacherAttendance) {
            if (record.teacherLoginId.equals(teacher.loginId)
                    && record.attendanceDate.compareTo(today) < 0
                    && record.attendanceDate.compareTo(previousDate) > 0) {
                previousDate = record.attendanceDate;
                previousCode = record.dailyCode;
            }
        }

        while (true) {
            String code = String.format(Locale.ROOT, "%06d", dailyCodeRandom.nextInt(1000000));
            boolean alreadyUsedToday = false;
            for (TeacherAttendance record : teacherAttendance) {
                if (record.attendanceDate.equals(today) && record.dailyCode.equals(code)) {
                    alreadyUsedToday = true;
                    break;
                }
            }
            if (!alreadyUsedToday && !code.equals(previousCode)) {
                return code;
            }
        }
    }

    // Check whether a student supplied the active code for their own branch today.
    private static boolean isValidBranchCode(String branch, String today, String dailyCode) {
        if (dailyCode == null) {
            return false;
        }
        for (TeacherAttendance record : teacherAttendance) {
            if (record.branch.equals(branch) && record.attendanceDate.equals(today)
                    && record.dailyCode.equalsIgnoreCase(dailyCode.trim())) {
                return true;
            }
        }
        return false;
    }

    // Return a clear campus-distance error when live geofence checks are enabled.
    private static String campusLocationError(Map<String, String> fields) {
        if (BYPASS_GEO_FOR_LOCAL_TESTING) {
            return null;
        }
        String latitudeValue = fields.get("latitude");
        String longitudeValue = fields.get("longitude");
        if (latitudeValue == null || longitudeValue == null
                || latitudeValue.isBlank() || longitudeValue.isBlank()) {
            return "Location access is required to mark attendance.";
        }

        double latitude;
        double longitude;
        try {
            latitude = Double.parseDouble(latitudeValue);
            longitude = Double.parseDouble(longitudeValue);
        } catch (NumberFormatException exception) {
            return "A valid campus location is required to mark attendance.";
        }
        if (!Double.isFinite(latitude) || !Double.isFinite(longitude)
                || latitude < -90.0 || latitude > 90.0 || longitude < -180.0 || longitude > 180.0) {
            return "A valid campus location is required to mark attendance.";
        }

        double distance = distanceFromCampusMeters(latitude, longitude);
        if (distance > MAX_RADIUS_METERS) {
            return String.format(Locale.ROOT,
                    "You are %.1f meters from campus. Attendance requires being within %.0f meters.",
                    distance, MAX_RADIUS_METERS);
        }
        return null;
    }

    // Calculate distance from campus using the Haversine formula.
    private static double distanceFromCampusMeters(double latitude, double longitude) {
        double earthRadiusMeters = 6371000.0;
        double latitudeDifference = Math.toRadians(latitude - CAMPUS_LAT);
        double longitudeDifference = Math.toRadians(longitude - CAMPUS_LNG);
        double campusLatitudeRadians = Math.toRadians(CAMPUS_LAT);
        double latitudeRadians = Math.toRadians(latitude);
        double haversineValue = Math.sin(latitudeDifference / 2.0) * Math.sin(latitudeDifference / 2.0)
                + Math.cos(campusLatitudeRadians) * Math.cos(latitudeRadians)
                * Math.sin(longitudeDifference / 2.0) * Math.sin(longitudeDifference / 2.0);
        return 2.0 * earthRadiusMeters * Math.asin(Math.sqrt(haversineValue));
    }

    // Normalize identifiers for consistent lookup and CSV storage.
    private static String normalizeIdentifier(String value) {
        String cleaned = cleanField(value);
        return cleaned == null ? null : cleaned.toUpperCase(Locale.ROOT);
    }

    // Trim user data and reject blank, oversized, or control-character fields.
    private static String cleanField(String value) {
        if (value == null) {
            return null;
        }
        String cleaned = value.trim();
        if (cleaned.isEmpty() || cleaned.length() > 60) {
            return null;
        }
        for (int index = 0; index < cleaned.length(); index++) {
            if (Character.isISOControl(cleaned.charAt(index))) {
                return null;
            }
        }
        return cleaned;
    }

    // Keep leave reasons on one CSV-safe line and allow a longer explanation than a name.
    private static String cleanReason(String value) {
        if (value == null) {
            return null;
        }
        String cleaned = value.replace('\r', ' ').replace('\n', ' ').trim();
        if (cleaned.isEmpty() || cleaned.length() > 500) {
            return null;
        }
        for (int index = 0; index < cleaned.length(); index++) {
            if (Character.isISOControl(cleaned.charAt(index))) {
                return null;
            }
        }
        return cleaned;
    }

    // Accept only the three workflow states used by leave applications.
    private static boolean isValidLeaveStatus(String status) {
        return "Pending".equals(status) || "Approved".equals(status) || "Rejected".equals(status);
    }

    // Quote and escape fields before writing valid CSV.
    private static String csvRow(String... fields) {
        List<String> escaped = new ArrayList<>();
        for (String field : fields) {
            escaped.add("\"" + field.replace("\"", "\"\"") + "\"");
        }
        return String.join(",", escaped);
    }

    // Parse a single CSV row, including quoted commas and escaped quotes.
    private static List<String> parseCsvLine(String line) throws IOException {
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean quoted = false;
        for (int index = 0; index < line.length(); index++) {
            char current = line.charAt(index);
            if (quoted) {
                if (current == '"') {
                    if (index + 1 < line.length() && line.charAt(index + 1) == '"') {
                        field.append('"');
                        index++;
                    } else {
                        quoted = false;
                    }
                } else {
                    field.append(current);
                }
            } else if (current == ',') {
                fields.add(field.toString());
                field.setLength(0);
            } else if (current == '"' && field.length() == 0) {
                quoted = true;
            } else {
                field.append(current);
            }
        }
        if (quoted) {
            throw new IOException("Invalid quoted CSV field");
        }
        fields.add(field.toString());
        return fields;
    }

    // ================= 8. HTTP, JSON, AND STATIC FILE HELPERS =================
    // Serve only the application's three known frontend files.
    private static void handleStaticFiles(HttpExchange exchange) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Allow", "GET");
            sendText(exchange, 405, "Method not allowed", "text/plain; charset=utf-8");
            return;
        }

        String path = exchange.getRequestURI().getPath();
        String fileName;
        String contentType;
        if ("/".equals(path) || "/index.html".equals(path)) {
            fileName = "index.html";
            contentType = "text/html; charset=utf-8";
        } else if ("/style.css".equals(path)) {
            fileName = "style.css";
            contentType = "text/css; charset=utf-8";
        } else if ("/app.js".equals(path)) {
            fileName = "app.js";
            contentType = "text/javascript; charset=utf-8";
        } else {
            sendText(exchange, 404, "Not found", "text/plain; charset=utf-8");
            return;
        }

        Path file = Path.of(fileName);
        if (!Files.isRegularFile(file)) {
            sendText(exchange, 404, "Frontend file not found: " + fileName, "text/plain; charset=utf-8");
            return;
        }
        byte[] content = Files.readAllBytes(file);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(200, content.length);
        try (var output = exchange.getResponseBody()) {
            output.write(content);
        }
    }

    // Read JSON string fields from the small browser API request bodies.
    private static Map<String, String> readJsonFields(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, String> fields = new LinkedHashMap<>();
        Pattern property = Pattern.compile("\"((?:\\\\.|[^\"\\\\])*)\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"");
        Matcher matcher = property.matcher(body);
        while (matcher.find()) {
            fields.put(decodeJsonString(matcher.group(1)), decodeJsonString(matcher.group(2)));
        }
        if (!body.stripLeading().startsWith("{") || !body.stripTrailing().endsWith("}")) {
            throw new IllegalArgumentException("Expected a JSON object");
        }
        return fields;
    }

    // Decode standard JSON string escapes.
    private static String decodeJsonString(String value) {
        StringBuilder decoded = new StringBuilder();
        for (int index = 0; index < value.length(); index++) {
            char current = value.charAt(index);
            if (current != '\\') {
                decoded.append(current);
                continue;
            }
            if (++index >= value.length()) {
                throw new IllegalArgumentException("Invalid JSON escape");
            }
            char escaped = value.charAt(index);
            if (escaped == '"' || escaped == '\\' || escaped == '/') {
                decoded.append(escaped);
            } else if (escaped == 'b') {
                decoded.append('\b');
            } else if (escaped == 'f') {
                decoded.append('\f');
            } else if (escaped == 'n') {
                decoded.append('\n');
            } else if (escaped == 'r') {
                decoded.append('\r');
            } else if (escaped == 't') {
                decoded.append('\t');
            } else if (escaped == 'u') {
                if (index + 4 >= value.length()) {
                    throw new IllegalArgumentException("Invalid Unicode escape");
                }
                try {
                    decoded.append((char) Integer.parseInt(value.substring(index + 1, index + 5), 16));
                } catch (NumberFormatException exception) {
                    throw new IllegalArgumentException("Invalid Unicode escape", exception);
                }
                index += 4;
            } else {
                throw new IllegalArgumentException("Invalid JSON escape");
            }
        }
        return decoded.toString();
    }

    // Escape values before returning JSON strings.
    private static String jsonString(String value) {
        StringBuilder escaped = new StringBuilder("\"");
        for (char current : value.toCharArray()) {
            if (current == '"') {
                escaped.append("\\\"");
            } else if (current == '\\') {
                escaped.append("\\\\");
            } else if (current == '\b') {
                escaped.append("\\b");
            } else if (current == '\f') {
                escaped.append("\\f");
            } else if (current == '\n') {
                escaped.append("\\n");
            } else if (current == '\r') {
                escaped.append("\\r");
            } else if (current == '\t') {
                escaped.append("\\t");
            } else if (current < 0x20) {
                escaped.append(String.format("\\u%04x", (int) current));
            } else {
                escaped.append(current);
            }
        }
        return escaped.append('"').toString();
    }

    // Read a decoded query-string value such as rollNo.
    private static String queryParameter(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) {
            return null;
        }
        String[] parts = query.split("&");
        for (String part : parts) {
            String[] pair = part.split("=", 2);
            String key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            if (name.equals(key)) {
                return pair.length > 1 ? URLDecoder.decode(pair[1], StandardCharsets.UTF_8) : "";
            }
        }
        return null;
    }

    // Return a JSON error object using the shared escaping helper.
    private static String errorJson(String message) {
        return "{\"error\":" + jsonString(message) + "}";
    }

    // Send JSON with no-store caching headers.
    private static void sendJson(HttpExchange exchange, int statusCode, String body) throws IOException {
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        sendText(exchange, statusCode, body, "application/json; charset=utf-8");
    }

    // Send a UTF-8 response and close the response stream.
    private static void sendText(HttpExchange exchange, int statusCode, String body, String contentType)
            throws IOException {
        byte[] content = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(statusCode, content.length);
        try (var output = exchange.getResponseBody()) {
            output.write(content);
        }
    }

    // ================= 9. DOMAIN DATA CLASSES =================
    // Keep a calendar row's student identity and status together for API responses.
    private static final class CalendarEntry {
        private final String rollNo;
        private final String enrollmentNo;
        private final String name;
        private final String branch;
        private final String date;
        private final String status;

        private CalendarEntry(Student student, String date, String status) {
            this.rollNo = student.rollNo;
            this.enrollmentNo = student.enrollmentNo;
            this.name = student.name;
            this.branch = student.branch;
            this.date = date;
            this.status = status;
        }

        // Convert one filtered attendance row to JSON.
        private String toJson() {
            return "{\"rollNo\":" + jsonString(rollNo)
                    + ",\"enrollmentNo\":" + jsonString(enrollmentNo)
                    + ",\"name\":" + jsonString(name)
                    + ",\"branch\":" + jsonString(branch)
                    + ",\"date\":" + jsonString(date)
                    + ",\"status\":" + jsonString(status) + "}";
        }
    }

    // Store each student's leave request and its branch teacher's decision.
    private static final class LeaveApplication {
        private final String leaveId;
        private final String rollNo;
        private final String studentName;
        private final String enrollmentNo;
        private final String branch;
        private final String fromDate;
        private final String toDate;
        private final String reason;
        private String status;
        private final String submittedAt;
        private String reviewedAt;

        private LeaveApplication(String leaveId, String rollNo, String studentName, String enrollmentNo,
                String branch, String fromDate, String toDate, String reason, String status,
                String submittedAt, String reviewedAt) {
            this.leaveId = leaveId;
            this.rollNo = rollNo;
            this.studentName = studentName;
            this.enrollmentNo = enrollmentNo;
            this.branch = branch;
            this.fromDate = fromDate;
            this.toDate = toDate;
            this.reason = reason;
            this.status = status;
            this.submittedAt = submittedAt;
            this.reviewedAt = reviewedAt;
        }

        // Return enough request details for the student and their branch teacher.
        private String toJson() {
            return "{\"leaveId\":" + jsonString(leaveId)
                    + ",\"rollNo\":" + jsonString(rollNo)
                    + ",\"studentName\":" + jsonString(studentName)
                    + ",\"enrollmentNo\":" + jsonString(enrollmentNo)
                    + ",\"branch\":" + jsonString(branch)
                    + ",\"fromDate\":" + jsonString(fromDate)
                    + ",\"toDate\":" + jsonString(toDate)
                    + ",\"reason\":" + jsonString(reason)
                    + ",\"status\":" + jsonString(status)
                    + ",\"submittedAt\":" + jsonString(submittedAt)
                    + ",\"reviewedAt\":" + jsonString(reviewedAt) + "}";
        }
    }

    // Keep each daily teacher check-in and its branch code in one plain data class.
    private static final class TeacherAttendance {
        private final String teacherLoginId;
        private final String teacherName;
        private final String branch;
        private final String attendanceDate;
        private final String loginTime;
        private final String dailyCode;

        private TeacherAttendance(String teacherLoginId, String teacherName, String branch,
                String attendanceDate, String loginTime, String dailyCode) {
            this.teacherLoginId = teacherLoginId;
            this.teacherName = teacherName;
            this.branch = branch;
            this.attendanceDate = attendanceDate;
            this.loginTime = loginTime;
            this.dailyCode = dailyCode;
        }

        // Hide the student-facing code from the admin's attendance log.
        private String toJson(boolean includeDailyCode) {
            String json = "{\"teacherLoginId\":" + jsonString(teacherLoginId)
                    + ",\"teacherName\":" + jsonString(teacherName)
                    + ",\"branch\":" + jsonString(branch)
                    + ",\"date\":" + jsonString(attendanceDate)
                    + ",\"loginTime\":" + jsonString(loginTime);
            if (includeDailyCode) {
                json += ",\"dailyCode\":" + jsonString(dailyCode);
            }
            return json + "}";
        }
    }

    // Keep the five role types plain and explicit for easy maintenance.
    private static final class Teacher {
        private final String teacherName;
        private final String loginId;
        private final String branchCode;
        private final String branch;

        private Teacher(String teacherName, String loginId, String branchCode, String branch) {
            this.teacherName = teacherName;
            this.loginId = loginId;
            this.branchCode = branchCode;
            this.branch = branch;
        }

        // Convert teacher directory details to a JSON object.
        private String toJson() {
            return "{\"teacherName\":" + jsonString(teacherName)
                    + ",\"loginId\":" + jsonString(loginId)
                    + ",\"branchCode\":" + jsonString(branchCode)
                    + ",\"branch\":" + jsonString(branch) + "}";
        }
    }

    private static final class Session {
        private final String token;
        private final String username;
        private final String role;
        private final String displayName;
        private final String branch;
        private final String branchCode;
        private final String loginId;
        private final String enrollmentNo;
        private String dailyCode = "";

        private Session(String token, String username, String role, String displayName,
                String branch, String branchCode, String loginId, String enrollmentNo) {
            this.token = token;
            this.username = username;
            this.role = role;
            this.displayName = displayName;
            this.branch = branch;
            this.branchCode = branchCode;
            this.loginId = loginId;
            this.enrollmentNo = enrollmentNo;
        }

        // Include the complete signed-in profile in the current-session response.
        private String toJson() {
            return "{\"username\":" + jsonString(username)
                    + ",\"role\":" + jsonString(role)
                    + ",\"displayName\":" + jsonString(displayName)
                    + ",\"branch\":" + jsonString(branch)
                    + ",\"branchCode\":" + jsonString(branchCode)
                    + ",\"loginId\":" + jsonString(loginId)
                    + ",\"enrollmentNo\":" + jsonString(enrollmentNo)
                    + ",\"dailyCode\":" + jsonString(dailyCode) + "}";
        }

        // Include the bearer token after a successful login.
        private String toLoginJson() {
            String profile = toJson();
            return "{\"token\":" + jsonString(token) + "," + profile.substring(1);
        }
    }

    private static final class Student {
        private final String rollNo;
        private final String enrollmentNo;
        private final String name;
        private final String branch;
        private final Map<String, Boolean> attendance = new LinkedHashMap<>();

        private Student(String rollNo, String enrollmentNo, String name, String branch) {
            this.rollNo = rollNo;
            this.enrollmentNo = enrollmentNo;
            this.name = name;
            this.branch = branch;
        }

        // Calculate attendance totals and return a student directory JSON object.
        private String toJson() {
            int presentDays = 0;
            for (boolean present : attendance.values()) {
                if (present) {
                    presentDays++;
                }
            }
            int totalDays = attendance.size();
            int percentage = totalDays == 0 ? 0 : (int) Math.round(100.0 * presentDays / totalDays);
            Boolean today = attendance.get(LocalDate.now().toString());
            String todayStatus = today == null ? "null" : jsonString(today ? "present" : "absent");
            return "{\"rollNo\":" + jsonString(rollNo)
                    + ",\"enrollmentNo\":" + jsonString(enrollmentNo)
                    + ",\"name\":" + jsonString(name)
                    + ",\"branch\":" + jsonString(branch)
                    + ",\"attendancePercentage\":" + percentage
                    + ",\"presentDays\":" + presentDays
                    + ",\"totalDays\":" + totalDays
                    + ",\"todayStatus\":" + todayStatus + "}";
        }
    }
}
