// ================= 1. PAGE ELEMENTS AND APPLICATION STATE =================
const CAMPUS_LAT = 28.8030;
const CAMPUS_LNG = 79.0250;
const MAX_RADIUS_METERS = 100;
// Set this to false before live college deployment so the browser enforces the campus GPS boundary.
const BYPASS_GEO_FOR_LOCAL_TESTING = true;

const loginScreen = document.querySelector('#loginScreen');
const loginForm = document.querySelector('#loginForm');
const roleSelector = document.querySelector('#roleSelector');
const loginName = document.querySelector('#loginName');
const loginPassword = document.querySelector('#loginPassword');
const loginIdentifier = document.querySelector('#loginIdentifier');
const loginPasswordField = document.querySelector('#loginPasswordField');
const loginIdentifierField = document.querySelector('#loginIdentifierField');
const loginError = document.querySelector('#loginError');
const dashboard = document.querySelector('#dashboard');
const pageContent = document.querySelector('#pageContent');
const mainNavigation = document.querySelector('#mainNavigation');
const calendarButton = document.querySelector('#calendarButton');
const logoutButton = document.querySelector('#logoutButton');
const sessionBadge = document.querySelector('#sessionBadge');
const notice = document.querySelector('#notice');
const studentDialog = document.querySelector('#studentDialog');
const studentForm = document.querySelector('#studentForm');
const studentBranch = document.querySelector('#studentBranch');
const leaveDialog = document.querySelector('#leaveDialog');
const leaveForm = document.querySelector('#leaveForm');

const branches = [
  'Computer Science and Engineering',
  'Electrical Engineering',
  'Electrical (I.C.)',
  'Electronics Engineering',
  'Industrial Control'
];

let token = sessionStorage.getItem('attendwiseToken');
let session = null;
let currentPage = 'dashboard';
let currentBranch = '';
let noticeTimer = null;
let calendarFromDate = '';
let calendarToDate = '';
let calendarBranch = '';

// ================= 2. SHARED DISPLAY AND REQUEST HELPERS =================
// Ask the browser for the current coordinates when a role needs location validation.
function getBrowserLocation() {
  return new Promise(function (resolve, reject) {
    if (!navigator.geolocation) {
      if (BYPASS_GEO_FOR_LOCAL_TESTING) {
        resolve(null);
      } else {
        reject(new Error('This browser does not support location access.'));
      }
      return;
    }

    navigator.geolocation.getCurrentPosition(function (position) {
      resolve({
        latitude: position.coords.latitude,
        longitude: position.coords.longitude
      });
    }, function () {
      if (BYPASS_GEO_FOR_LOCAL_TESTING) {
        resolve(null);
      } else {
        reject(new Error('Allow location access to continue with attendance.'));
      }
    }, {
      enableHighAccuracy: true,
      timeout: 10000,
      maximumAge: 0
    });
  });
}

// Check the browser location using the same Haversine distance calculation as the server.
function validateBrowserLocation(location) {
  if (BYPASS_GEO_FOR_LOCAL_TESTING || !location) {
    return;
  }
  const earthRadiusMeters = 6371000;
  const latitudeDifference = (location.latitude - CAMPUS_LAT) * Math.PI / 180;
  const longitudeDifference = (location.longitude - CAMPUS_LNG) * Math.PI / 180;
  const campusLatitudeRadians = CAMPUS_LAT * Math.PI / 180;
  const latitudeRadians = location.latitude * Math.PI / 180;
  const haversineValue = Math.sin(latitudeDifference / 2) * Math.sin(latitudeDifference / 2)
    + Math.cos(campusLatitudeRadians) * Math.cos(latitudeRadians)
    * Math.sin(longitudeDifference / 2) * Math.sin(longitudeDifference / 2);
  const distance = 2 * earthRadiusMeters * Math.asin(Math.sqrt(haversineValue));
  if (distance > MAX_RADIUS_METERS) {
    throw new Error('You are ' + distance.toFixed(1) + ' meters from campus. Attendance requires being within '
      + MAX_RADIUS_METERS + ' meters.');
  }
}

// Convert optional browser coordinates into the string fields accepted by the API.
function getLocationFields(location) {
  if (!location) {
    return { latitude: '', longitude: '' };
  }
  return {
    latitude: String(location.latitude),
    longitude: String(location.longitude)
  };
}

// Escape server-provided values before placing them into HTML.
function escapeHtml(value) {
  return String(value == null ? '' : value).replace(/[&<>"']/g, function (character) {
    const replacements = {
      '&': '&amp;',
      '<': '&lt;',
      '>': '&gt;',
      '"': '&quot;',
      "'": '&#39;'
    };
    return replacements[character];
  });
}

// Show a short status message after a successful or failed action.
function showNotice(message, isError) {
  window.clearTimeout(noticeTimer);
  notice.textContent = message;
  notice.classList.toggle('error', Boolean(isError));
  notice.hidden = false;
  noticeTimer = window.setTimeout(function () {
    notice.hidden = true;
  }, 4500);
}

// Send JSON to the server and report non-success responses to the caller.
async function requestJson(url, options, includeToken) {
  const requestOptions = options || {};
  const headers = Object.assign({ 'Content-Type': 'application/json' }, requestOptions.headers || {});
  if (includeToken !== false && token) {
    headers.Authorization = 'Bearer ' + token;
  }
  const response = await fetch(url, Object.assign({}, requestOptions, { headers: headers }));
  let data = {};
  try {
    data = await response.json();
  } catch (error) {
    data = {};
  }
  if (!response.ok) {
    const requestError = new Error(data.error || 'The request could not be completed.');
    requestError.status = response.status;
    throw requestError;
  }
  return data;
}

// Build the shared page heading with today's local date.
function renderWelcome(eyebrow, title, copy) {
  const date = new Intl.DateTimeFormat(undefined, {
    weekday: 'short',
    month: 'short',
    day: 'numeric',
    year: 'numeric'
  }).format(new Date());
  return '<section class="welcome"><div><p class="eyebrow">' + escapeHtml(eyebrow)
    + '</p><h1>' + escapeHtml(title) + '</h1><p class="welcome-copy">' + escapeHtml(copy)
    + '</p></div><div class="today-card"><span class="today-icon" aria-hidden="true">▦</span>'
    + '<span><small>TODAY</small><strong>' + escapeHtml(date) + '</strong></span></div></section>';
}

// ================= 3. LOGIN AND ROLE VALIDATION =================
// Ask only for the credentials required by the selected account type.
function updateLoginFields() {
  const selectedRole = roleSelector.value;
  const isStudent = selectedRole === 'student';
  loginPasswordField.hidden = isStudent;
  loginIdentifierField.hidden = !isStudent;
  loginPassword.required = !isStudent;
  loginIdentifier.required = isStudent;
  if (selectedRole === 'admin') {
    loginName.placeholder = 'Admin or Principal';
    loginPassword.placeholder = 'Admin password';
  } else if (selectedRole === 'teacher') {
    loginName.placeholder = 'Your teacher name';
    loginPassword.placeholder = 'Branch code, e.g. CSE355';
  } else {
    loginName.placeholder = 'Your student name';
    loginIdentifier.placeholder = 'Roll number or enrollment number';
  }
}

// Return the signed-in user to the unified login screen.
function showLogin(message) {
  token = null;
  session = null;
  sessionStorage.removeItem('attendwiseToken');
  dashboard.hidden = true;
  loginScreen.hidden = false;
  loginError.textContent = message || '';
  loginError.hidden = !message;
  loginPassword.value = '';
  loginIdentifier.value = '';
}

// Adjust tabs to the permissions of the signed-in account.
function updateNavigation() {
  const tabs = mainNavigation.querySelectorAll('.nav-tab');
  tabs.forEach(function (tab) {
    let visible = true;
    const allowedRoles = tab.dataset.roles;
    if (allowedRoles && allowedRoles.split(',').indexOf(session.role) === -1) {
      visible = false;
    }
    if (tab.dataset.branch && session.role !== 'admin' && tab.dataset.branch !== session.branch) {
      visible = false;
    }
    tab.hidden = !visible;
  });
}

// Open the application shell for the authenticated user.
function showDashboard(userSession) {
  session = userSession;
  loginScreen.hidden = true;
  dashboard.hidden = false;
  calendarButton.hidden = session.role !== 'admin';
  sessionBadge.textContent = session.displayName + ' · ' + session.role;
  updateNavigation();
  document.title = 'Attendwise | ' + session.displayName;
}

// Submit the selected role's credentials to the server.
async function submitLogin(event) {
  event.preventDefault();
  const submitButton = loginForm.querySelector('button[type="submit"]');
  submitButton.disabled = true;
  loginError.hidden = true;
  const credentials = {
    role: roleSelector.value,
    name: loginName.value.trim(),
    password: loginPassword.value,
    identifier: loginIdentifier.value.trim()
  };
  try {
    if (credentials.role === 'teacher' || credentials.role === 'student') {
      const location = await getBrowserLocation();
      validateBrowserLocation(location);
      Object.assign(credentials, getLocationFields(location));
    }
    const loggedInSession = await requestJson('/api/login', {
      method: 'POST',
      body: JSON.stringify(credentials)
    }, false);
    token = loggedInSession.token;
    sessionStorage.setItem('attendwiseToken', token);
    showDashboard(loggedInSession);
    loginForm.reset();
    updateLoginFields();
    currentPage = 'dashboard';
    selectActiveTab('dashboard', '');
    await renderCurrentPage();
  } catch (error) {
    loginError.textContent = error.message;
    loginError.hidden = false;
  } finally {
    submitButton.disabled = false;
  }
}

// Revoke the server session when possible, then clear the browser session.
async function logout() {
  let message = '';
  if (token) {
    try {
      await requestJson('/api/logout', { method: 'POST' });
    } catch (error) {
      message = error.status === 401 ? 'Your session expired. Please sign in again.' : 'Signed out locally; the server could not be reached.';
    }
  }
  showLogin(message);
}

// ================= 4. NAVIGATION AND PAGE RENDERING =================
// Keep the selected tab and route state in sync.
function selectActiveTab(page, branch) {
  const tabs = mainNavigation.querySelectorAll('.nav-tab');
  tabs.forEach(function (tab) {
    const isActive = tab.dataset.page === page
      && (page !== 'branch' || tab.dataset.branch === branch);
    tab.classList.toggle('active', isActive);
  });
  calendarButton.classList.toggle('active', page === 'calendar');
}

// Route clicks to a role-appropriate dashboard, directory, attendance, or branch.
async function navigateTo(page, branch) {
  currentPage = page;
  currentBranch = branch || '';
  selectActiveTab(currentPage, currentBranch);
  await renderCurrentPage();
}

// Render the selected view and display server failures instead of hiding them.
async function renderCurrentPage() {
  pageContent.innerHTML = '<div class="empty-state">Loading college records...</div>';
  try {
    if (currentPage === 'admin') {
      await renderAdminPage();
    } else if (currentPage === 'calendar') {
      await renderCalendarPage();
    } else if (currentPage === 'attendance') {
      await renderAttendancePage();
    } else if (currentPage === 'branch') {
      await renderBranchPage(currentBranch);
    } else {
      await renderHomePage();
    }
  } catch (error) {
    if (error.status === 401) {
      showLogin('Your session expired. Please sign in again.');
      return;
    }
    pageContent.innerHTML = '<div class="notice error">' + escapeHtml(error.message) + '</div>';
  }
}

// Load the navigation dashboard and current user's profile.
async function renderHomePage() {
  const students = await requestJson('/api/students');
  const studentProfile = session.role === 'student' && students.length ? students[0] : null;
  let leaveApplications = [];
  if (session.role === 'student' || session.role === 'teacher') {
    leaveApplications = await requestJson('/api/leaves');
  }
  const attendanceHint = session.role === 'student'
    ? 'Your personal attendance record and profile.'
    : 'Manage attendance and student records for your assigned branch.';
  let statsMarkup = '<div class="stats-grid">';
  if (studentProfile) {
    const standing = studentProfile.attendancePercentage < 75 ? 'Below 75%' : 'On track';
    statsMarkup += statCard('Attendance', studentProfile.attendancePercentage + '%', standing);
    statsMarkup += statCard('Days present', studentProfile.presentDays, 'Present days');
    statsMarkup += statCard('Days recorded', studentProfile.totalDays, 'Attendance records');
    statsMarkup += statCard('Branch', studentProfile.branch, 'Your assigned branch');
  } else {
    statsMarkup += statCard('Students in view', students.length, session.role === 'admin' ? 'College directory' : session.branch);
    statsMarkup += statCard('Your role', session.role, session.branch || 'College-wide access');
    statsMarkup += statCard('Branch code', session.branchCode || '—', session.role === 'admin' ? 'Principal access' : 'Assigned branch');
    statsMarkup += statCard('Branches', branches.length, 'College-wide capacity across five branches');
  }
  statsMarkup += '</div>';
  const identity = session.role === 'student'
    ? 'Roll number: ' + session.username + (session.enrollmentNo ? ' · Enrollment: ' + session.enrollmentNo : '')
    : session.role === 'admin' ? 'Administrator / Principal' : 'Login ID: ' + session.loginId;
  let rolePanelMarkup = '';
  if (studentProfile) {
    const isMarked = studentProfile.todayStatus === 'present';
    const hasAttendance = studentProfile.todayStatus !== null;
    const attendanceStatus = isMarked ? 'Marked (Present)' : hasAttendance ? 'Marked (Absent)' : 'Not Marked yet';
    rolePanelMarkup = '<section class="content-card self-attendance-card"><div class="card-heading"><div>'
      + '<p class="eyebrow">STUDENT SELF-ATTENDANCE</p><h2>Today\'s attendance</h2>'
      + '<p class="section-copy">Enter the daily code shared by your assigned branch teacher.</p></div></div>'
      + '<div class="self-attendance-body"><div class="attendance-status-banner '
      + (isMarked ? 'present' : hasAttendance ? 'absent' : 'not-marked') + '" role="status"><strong>' + attendanceStatus + '</strong>'
      + '<span>' + (hasAttendance ? 'Your attendance has been recorded for today.' : 'Your attendance has not been recorded for today.') + '</span></div>'
      + (hasAttendance ? '' : '<form id="selfAttendanceForm" class="self-attendance-form">'
        + '<label class="form-field">Teacher daily branch code<input name="dailyCode" required maxlength="12" autocomplete="one-time-code" placeholder="Enter today\'s code"></label>'
        + '<button class="primary-button" type="submit">Submit attendance</button></form>') + '</div></section>';
    rolePanelMarkup += renderStudentLeaveApplications(leaveApplications);
  } else if (session.role === 'teacher') {
    rolePanelMarkup = renderTeacherDailyCode();
    rolePanelMarkup += renderTeacherLeaveApplications(leaveApplications);
  }
  pageContent.innerHTML = renderWelcome('COLLEGE ATTENDANCE ERP', 'Welcome, ' + session.displayName, attendanceHint)
    + statsMarkup
    + rolePanelMarkup
    + '<section class="profile-card"><span class="profile-avatar">' + escapeHtml(initials(session.displayName))
    + '</span><div><p class="eyebrow">SIGNED-IN PROFILE</p><h2>' + escapeHtml(session.displayName)
    + '</h2><p class="profile-meta">' + escapeHtml(identity) + '</p></div></section>'
    + '<p class="page-footnote">Student and attendance records are persisted by the college server.</p>';
}

// Create a simple summary card.
function statCard(label, value, note) {
  return '<article class="stat-card"><span class="stat-label">' + escapeHtml(label)
    + '</span><strong class="stat-value">' + escapeHtml(value)
    + '</strong><span class="stat-note">' + escapeHtml(note) + '</span></article>';
}

// Display the teacher's branch code prominently for the current date.
function renderTeacherDailyCode() {
  return '<section class="daily-code-card"><div><p class="eyebrow">TODAY\'S CLASS CODE</p>'
    + '<h2>Share this code with your students</h2><p class="section-copy">Code rotates automatically each date.</p></div>'
    + '<strong class="daily-code-value">' + escapeHtml(session.dailyCode || 'Unavailable') + '</strong></section>';
}

// Show each student's leave request and its current review status.
function renderStudentLeaveApplications(leaveApplications) {
  let requestCards = '';
  for (const application of leaveApplications) {
    const statusClass = application.status.toLowerCase();
    const statusText = application.status === 'Approved'
      ? 'Leave Approved'
      : application.status === 'Rejected' ? 'Leave Rejected' : 'Pending Teacher Approval';
    requestCards += '<article class="leave-request-card"><h3>' + escapeHtml(application.fromDate)
      + ' to ' + escapeHtml(application.toDate) + '</h3><p>' + escapeHtml(application.reason)
      + '</p><span class="leave-status-banner ' + statusClass + '">' + statusText + '</span></article>';
  }
  return '<section class="content-card"><div class="card-heading"><div><p class="eyebrow">LEAVE / CHHUTI</p>'
    + '<h2>Leave applications</h2><p class="section-copy">Your branch teacher reviews each request.</p></div>'
    + '<button class="primary-button" type="button" data-action="open-leave">Leave / Chhuti</button></div>'
    + '<div class="leave-request-list">' + (requestCards || '<div class="empty-state">You have not submitted a leave application yet.</div>')
    + '</div></section>';
}

// Show only the current teacher's branch requests and review controls.
function renderTeacherLeaveApplications(leaveApplications) {
  let requestCards = '';
  for (const application of leaveApplications) {
    const statusClass = application.status.toLowerCase();
    let actions = '';
    if (application.status === 'Pending') {
      actions = '<div class="leave-request-actions"><button class="small-button" type="button" data-action="review-leave" data-leave-id="'
        + escapeHtml(application.leaveId) + '" data-status="Approved">Accept</button>'
        + '<button class="small-button danger" type="button" data-action="review-leave" data-leave-id="'
        + escapeHtml(application.leaveId) + '" data-status="Rejected">Reject</button></div>';
    }
    requestCards += '<article class="leave-request-card"><h3>' + escapeHtml(application.studentName)
      + ' · ' + escapeHtml(application.rollNo) + '</h3><p>Enrollment: ' + escapeHtml(application.enrollmentNo)
      + '</p><p>Leave dates: ' + escapeHtml(application.fromDate) + ' to ' + escapeHtml(application.toDate)
      + '</p><p>Reason: ' + escapeHtml(application.reason) + '</p><span class="leave-status-banner '
      + statusClass + '">' + escapeHtml(application.status) + '</span>' + actions + '</article>';
  }
  return '<section class="content-card"><div class="card-heading"><div><p class="eyebrow">BRANCH REQUESTS</p>'
    + '<h2>Leave / Chhuti applications</h2><p class="section-copy">Only requests from your assigned branch are shown.</p></div></div>'
    + '<div class="leave-request-list">' + (requestCards || '<div class="empty-state">No leave applications are waiting for your branch.</div>')
    + '</div></section>';
}

// Make readable initials for student and staff profile blocks.
function initials(name) {
  const parts = String(name || '').trim().split(/\s+/);
  let result = '';
  for (let index = 0; index < parts.length && index < 2; index++) {
    if (parts[index]) {
      result += parts[index].charAt(0).toUpperCase();
    }
  }
  return result || 'U';
}

// ================= 5. ADMIN DIRECTORY AND BRANCH PAGES =================
// Show the complete student and teacher directories to administrators.
async function renderAdminPage() {
  const students = await requestJson('/api/students');
  const teachers = await requestJson('/api/teachers');
  let studentRows = '';
  for (const student of students) {
    studentRows += studentDirectoryRow(student, true);
  }
  let teacherRows = '';
  for (const teacher of teachers) {
    teacherRows += '<tr><td>' + escapeHtml(teacher.teacherName) + '</td><td>'
      + escapeHtml(teacher.loginId) + '</td><td>' + escapeHtml(teacher.branchCode)
      + '</td><td>' + escapeHtml(teacher.branch) + '</td></tr>';
  }
  pageContent.innerHTML = renderWelcome('ADMINISTRATION', 'Admin / Principal directory',
    'View every student and the assigned teacher credentials for all five branches.')
    + '<section class="profile-card"><span class="profile-avatar">' + escapeHtml(initials(session.displayName))
    + '</span><div><p class="eyebrow">ADMIN / PRINCIPAL PROFILE</p><h2>' + escapeHtml(session.displayName)
    + '</h2><p class="profile-meta">College-wide student and branch administration</p></div></section>'
    + '<section class="content-card"><div class="card-heading"><div><p class="eyebrow">ALL STUDENTS</p><h2>Student directory</h2>'
    + '<p class="section-copy">Roll number, enrollment number, name, and assigned branch.</p></div>'
    + '<button class="primary-button" type="button" data-action="add-student">＋ Add student</button></div>'
    + '<div class="table-wrap"><table><thead><tr><th>ROLL NO</th><th>ENROLLMENT NO</th><th>NAME</th><th>BRANCH</th><th>ACTION</th></tr></thead>'
    + '<tbody>' + studentRows + '</tbody></table>' + (students.length ? '' : '<div class="empty-state">No students are enrolled yet.</div>') + '</div></section>'
    + '<section class="content-card"><div class="card-heading"><div><p class="eyebrow">TEACHER ACCESS</p><h2>Teacher directory</h2>'
    + '<p class="section-copy">Branch login IDs and the branch codes used as teacher passwords.</p></div></div>'
    + '<div class="table-wrap"><table><thead><tr><th>TEACHER</th><th>LOGIN ID</th><th>BRANCH CODE</th><th>BRANCH</th></tr></thead>'
    + '<tbody>' + teacherRows + '</tbody></table></div></section>';
}

// Show only the selected branch roster and its assigned teacher profile.
async function renderBranchPage(branch) {
  if (!branch) {
    throw new Error('Choose a branch to view its records.');
  }
  const teachers = await requestJson('/api/teachers?branch=' + encodeURIComponent(branch));
  const students = await requestJson('/api/students?branch=' + encodeURIComponent(branch));
  const teacher = teachers.length ? teachers[0] : null;
  let rows = '';
  for (const student of students) {
    rows += studentDirectoryRow(student, session.role === 'admin' || session.role === 'teacher');
  }
  const teacherProfile = teacher
    ? '<section class="profile-card"><span class="profile-avatar">' + escapeHtml(initials(teacher.teacherName))
      + '</span><div><p class="eyebrow">ASSIGNED BRANCH TEACHER</p><h2>' + escapeHtml(teacher.teacherName)
      + '</h2><p class="profile-meta">' + escapeHtml(teacher.loginId) + ' · ' + escapeHtml(teacher.branchCode) + '</p></div></section>'
    : '<section class="profile-card"><div><p class="eyebrow">ASSIGNED BRANCH TEACHER</p><p class="profile-meta">No teacher profile is configured for this branch.</p></div></section>';
  const addButton = session.role === 'admin' || session.role === 'teacher'
    ? '<button class="primary-button" type="button" data-action="add-student">＋ Add student</button>' : '';
  pageContent.innerHTML = renderWelcome('BRANCH ROSTER', branch, 'This page contains only students assigned to this branch.')
    + teacherProfile
    + '<section class="content-card"><div class="card-heading"><div><p class="eyebrow">BRANCH STUDENTS</p><h2>' + escapeHtml(branch)
    + '</h2><p class="section-copy">' + students.length + ' enrolled student(s).</p></div>' + addButton + '</div>'
    + '<div class="table-wrap"><table><thead><tr><th>ROLL NO</th><th>ENROLLMENT NO</th><th>NAME</th><th>BRANCH</th>'
    + (session.role === 'admin' || session.role === 'teacher' ? '<th>ACTION</th>' : '')
    + '</tr></thead><tbody>' + rows + '</tbody></table>'
    + (students.length ? '' : '<div class="empty-state">No students are enrolled in this branch.</div>') + '</div></section>';
}

// Render one student row and include delete controls only for authorized roles.
function studentDirectoryRow(student, canRemove) {
  const removeCell = canRemove
    ? '<td><button class="small-button danger" type="button" data-action="remove-student" data-roll="' + escapeHtml(student.rollNo) + '">Remove</button></td>'
    : '';
  return '<tr><td>' + escapeHtml(student.rollNo) + '</td><td>' + escapeHtml(student.enrollmentNo)
    + '</td><td><span class="student-cell"><span class="avatar">' + escapeHtml(initials(student.name))
    + '</span><span class="student-name">' + escapeHtml(student.name) + '</span></span></td><td>'
    + escapeHtml(student.branch) + '</td>' + removeCell + '</tr>';
}

// ================= 6. TEACHER ATTENDANCE =================
// Load attendance for the teacher's own branch (or a full admin-selected roster).
async function renderAttendancePage() {
  const branch = session.role === 'teacher' ? session.branch : '';
  const query = branch ? '?branch=' + encodeURIComponent(branch) : '';
  const students = await requestJson('/api/students' + query);
  let teacherAttendanceMarkup = '';
  if (session.role === 'admin') {
    const teacherRecords = await requestJson('/api/teacher-attendance');
    let teacherRows = '';
    for (const record of teacherRecords) {
      teacherRows += '<tr><td>' + escapeHtml(record.teacherName) + '</td><td>'
        + escapeHtml(record.teacherLoginId) + '</td><td>' + escapeHtml(record.branch)
        + '</td><td>' + escapeHtml(record.date) + '</td><td>' + escapeHtml(record.loginTime) + '</td></tr>';
    }
    teacherAttendanceMarkup = '<section class="content-card"><div class="card-heading"><div>'
      + '<p class="eyebrow">TEACHER CHECK-INS</p><h2>Daily teacher attendance</h2>'
      + '<p class="section-copy">Automatic check-ins include the date and first login time for each day.</p></div></div>'
      + '<div class="table-wrap"><table><thead><tr><th>TEACHER</th><th>LOGIN ID</th><th>BRANCH</th><th>DATE</th><th>LOGIN TIME</th></tr></thead>'
      + '<tbody>' + teacherRows + '</tbody></table>'
      + (teacherRecords.length ? '' : '<div class="empty-state">No teacher check-ins have been recorded yet.</div>') + '</div></section>';
  }
  let rows = '';
  let present = 0;
  let absent = 0;
  let shortage = 0;
  for (const student of students) {
    const percentage = student.attendancePercentage;
    const todayStatus = student.todayStatus;
    if (todayStatus === 'present') {
      present++;
    } else if (todayStatus === 'absent') {
      absent++;
    }
    if (percentage < 75) {
      shortage++;
    }
    rows += '<tr><td><span class="student-cell"><span class="avatar">' + escapeHtml(initials(student.name))
      + '</span><span class="student-name">' + escapeHtml(student.name) + '</span></span></td><td>'
      + escapeHtml(student.rollNo) + '</td><td>' + escapeHtml(student.branch) + '</td><td><span class="badge'
      + (percentage < 75 ? ' low' : '') + '">' + percentage + '% (' + student.presentDays + '/' + student.totalDays + ')</span></td>'
      + '<td>' + (todayStatus ? escapeHtml(todayStatus) : '<span class="muted-cell">Not marked</span>') + '</td>'
      + '<td><div class="mark-actions"><button class="mark-button' + (todayStatus === 'present' ? ' active present' : '')
      + '" type="button" data-action="mark-attendance" data-roll="' + escapeHtml(student.rollNo) + '" data-status="present">Present</button>'
      + '<button class="mark-button absent' + (todayStatus === 'absent' ? ' active absent' : '')
      + '" type="button" data-action="mark-attendance" data-roll="' + escapeHtml(student.rollNo) + '" data-status="absent">Absent</button></div></td></tr>';
  }
  pageContent.innerHTML = renderWelcome('ATTENDANCE REGISTER', 'Teacher attendance',
    branch ? 'Mark and review attendance for ' + branch + '.' : 'College-wide attendance register for administrators.')
    + (session.role === 'teacher' ? renderTeacherDailyCode() : '')
    + '<div class="stats-grid">' + statCard('Students', students.length, branch || 'All branches')
    + statCard('Present today', present, 'Attendance marked present') + statCard('Absent today', absent, 'Attendance marked absent')
    + statCard('Below 75%', shortage, 'Attendance shortage') + '</div>'
    + '<section class="content-card"><div class="card-heading"><div><p class="eyebrow">ATTENDANCE REGISTER</p><h2>' + escapeHtml(branch || 'All branches')
    + '</h2><p class="section-copy">Mark attendance for today. Teachers can update their assigned branch only.</p></div></div>'
    + '<div class="table-wrap"><table><thead><tr><th>STUDENT</th><th>ROLL NO</th><th>BRANCH</th><th>ATTENDANCE</th><th>TODAY</th><th>MARK</th></tr></thead>'
    + '<tbody>' + rows + '</tbody></table>' + (students.length ? '' : '<div class="empty-state">No students are available for this attendance view.</div>') + '</div></section>'
    + teacherAttendanceMarkup;
}

// ================= 7. LEAVE APPLICATIONS AND ADMIN CALENDAR =================
// Load the selected six-month attendance history and build its printable report.
async function renderCalendarPage() {
  const query = new URLSearchParams();
  if (calendarFromDate) {
    query.set('from', calendarFromDate);
  }
  if (calendarToDate) {
    query.set('to', calendarToDate);
  }
  if (calendarBranch) {
    query.set('branch', calendarBranch);
  }
  const calendarData = await requestJson('/api/calendar?' + query.toString());
  if (!calendarFromDate) {
    calendarFromDate = calendarData.fromDate;
  }
  if (!calendarToDate) {
    calendarToDate = calendarData.toDate;
  }

  let branchOptions = '<option value="">All branches</option>';
  for (const branch of branches) {
    branchOptions += '<option value="' + escapeHtml(branch) + '"'
      + (calendarBranch === branch ? ' selected' : '') + '>' + escapeHtml(branch) + '</option>';
  }
  let rows = '';
  for (const record of calendarData.records) {
    rows += '<tr><td>' + escapeHtml(record.date) + '</td><td>' + escapeHtml(record.rollNo)
      + '</td><td>' + escapeHtml(record.enrollmentNo) + '</td><td>' + escapeHtml(record.name)
      + '</td><td>' + escapeHtml(record.branch) + '</td><td>' + escapeHtml(record.status) + '</td></tr>';
  }

  pageContent.innerHTML = renderWelcome('ADMIN REPORTS', 'Attendance calendar',
    'Review student attendance from the last six months by branch and date.')
    + '<section id="calendarReport" class="content-card"><div class="card-heading"><div>'
    + '<p class="eyebrow">SIX-MONTH HISTORY</p><h2>Attendance history report</h2>'
    + '<p class="section-copy">' + escapeHtml(calendarData.fromDate) + ' to ' + escapeHtml(calendarData.toDate) + '</p>'
    + '</div></div><div class="calendar-controls"><form id="calendarFilterForm" class="calendar-filters">'
    + '<label class="form-field">From<input name="fromDate" type="date" min="' + escapeHtml(calendarFromDate)
    + '" max="' + escapeHtml(calendarToDate) + '" value="' + escapeHtml(calendarFromDate) + '" required></label>'
    + '<label class="form-field">To<input name="toDate" type="date" min="' + escapeHtml(calendarFromDate)
    + '" max="' + escapeHtml(calendarToDate) + '" value="' + escapeHtml(calendarToDate) + '" required></label>'
    + '<label class="form-field">Branch<select name="branch">' + branchOptions + '</select></label>'
    + '<button class="primary-button" type="submit">Apply filters</button></form>'
    + '<div class="calendar-actions"><button class="secondary-button" type="button" data-action="download-calendar">Download PDF Report</button>'
    + '<button class="small-button danger" type="button" data-action="delete-old-records">Delete Old Records</button></div>'
    + '</div><div class="table-wrap"><table class="calendar-table"><thead><tr><th>DATE</th><th>ROLL NO</th>'
    + '<th>ENROLLMENT NO</th><th>STUDENT</th><th>BRANCH</th><th>STATUS</th></tr></thead><tbody>'
    + rows + '</tbody></table>' + (rows ? '' : '<div class="empty-state">No attendance records match these filters.</div>')
    + '</div></section>';
}

// Open the leave form with the signed-in student's identity and branch.
function openLeaveDialog() {
  leaveForm.reset();
  document.querySelector('#leaveStudentName').value = session.displayName;
  document.querySelector('#leaveStudentIdentifier').value = session.username + ' / ' + session.enrollmentNo;
  document.querySelector('#leaveStudentBranch').value = session.branch;
  leaveDialog.showModal();
}

// Save the student's leave request and refresh their status list.
async function submitLeaveApplication(event) {
  event.preventDefault();
  const submitButton = leaveForm.querySelector('button[type="submit"]');
  submitButton.disabled = true;
  const fields = new FormData(leaveForm);
  try {
    await requestJson('/api/leaves', {
      method: 'POST',
      body: JSON.stringify({
        fromDate: fields.get('fromDate'),
        toDate: fields.get('toDate'),
        reason: fields.get('reason')
      })
    });
    leaveDialog.close();
    showNotice('Leave application submitted to your branch teacher.', false);
    await renderCurrentPage();
  } catch (error) {
    if (error.status === 401) {
      showLogin('Your session expired. Please sign in again.');
    } else {
      showNotice(error.message, true);
    }
  } finally {
    submitButton.disabled = false;
  }
}

// Save a branch teacher's decision and show the updated application status.
async function reviewLeaveApplication(leaveId, status) {
  try {
    await requestJson('/api/leaves?leaveId=' + encodeURIComponent(leaveId), {
      method: 'PUT',
      body: JSON.stringify({ status: status })
    });
    showNotice(status === 'Approved' ? 'Leave Approved.' : 'Leave Rejected.', false);
    await renderCurrentPage();
  } catch (error) {
    if (error.status === 401) {
      showLogin('Your session expired. Please sign in again.');
    } else {
      showNotice(error.message, true);
    }
  }
}

// Ask for confirmation before removing attendance records older than six months.
async function deleteOldRecords() {
  if (!window.confirm('Delete student and teacher attendance records older than six months? Leave applications will be kept.')) {
    return;
  }
  try {
    const result = await requestJson('/api/calendar', { method: 'DELETE' });
    showNotice('Old records deleted: ' + result.deletedStudentRecords + ' student and '
      + result.deletedTeacherRecords + ' teacher records.', false);
    await renderCurrentPage();
  } catch (error) {
    if (error.status === 401) {
      showLogin('Your session expired. Please sign in again.');
    } else {
      showNotice(error.message, true);
    }
  }
}

// Open the browser's print dialog so the report can be saved as a PDF.
function downloadCalendarPdf() {
  window.print();
}

// ================= 8. STUDENT ADD, REMOVE, AND ATTENDANCE ACTIONS =================
// Open the student form and lock a teacher to their assigned branch.
function openStudentDialog() {
  studentForm.reset();
  studentBranch.disabled = session.role === 'teacher';
  if (session.role === 'teacher') {
    studentBranch.value = session.branch;
  }
  studentDialog.showModal();
}

// Save the new student, keeping teacher-created records within the teacher's branch.
async function addStudent(event) {
  event.preventDefault();
  const submitButton = studentForm.querySelector('button[type="submit"]');
  submitButton.disabled = true;
  const fields = Object.fromEntries(new FormData(studentForm));
  if (session.role === 'teacher') {
    fields.branch = session.branch;
  }
  try {
    await requestJson('/api/students', { method: 'POST', body: JSON.stringify(fields) });
    studentDialog.close();
    showNotice('Student added to the branch directory.', false);
    await renderCurrentPage();
  } catch (error) {
    if (error.status === 401) {
      showLogin('Your session expired. Please sign in again.');
    } else {
      showNotice(error.message, true);
    }
  } finally {
    submitButton.disabled = false;
  }
}

// Confirm removal before asking the server to delete a student and their history.
async function removeStudent(rollNo) {
  if (!window.confirm('Remove student ' + rollNo + ' and their attendance history?')) {
    return;
  }
  try {
    await requestJson('/api/students?rollNo=' + encodeURIComponent(rollNo), { method: 'DELETE' });
    showNotice('Student and attendance history removed.', false);
    await renderCurrentPage();
  } catch (error) {
    if (error.status === 401) {
      showLogin('Your session expired. Please sign in again.');
    } else {
      showNotice(error.message, true);
    }
  }
}

// Save present/absent status and refresh the attendance table.
async function markAttendance(rollNo, status) {
  try {
    let locationFields = {};
    if (session.role === 'teacher') {
      const location = await getBrowserLocation();
      validateBrowserLocation(location);
      locationFields = getLocationFields(location);
    }
    await requestJson('/api/attendance', {
      method: 'POST',
      body: JSON.stringify(Object.assign({ rollNo: rollNo, status: status }, locationFields))
    });
    showNotice('Attendance marked ' + status + '.', false);
    await renderCurrentPage();
  } catch (error) {
    if (error.status === 401) {
      showLogin('Your session expired. Please sign in again.');
    } else {
      showNotice(error.message, true);
    }
  }
}

// Submit a student's attendance with today's teacher code and current browser location.
async function submitStudentAttendance(event) {
  event.preventDefault();
  const form = event.target;
  const submitButton = form.querySelector('button[type="submit"]');
  submitButton.disabled = true;
  try {
    const location = await getBrowserLocation();
    validateBrowserLocation(location);
    const attendanceDetails = Object.assign({
      dailyCode: form.elements.dailyCode.value.trim()
    }, getLocationFields(location));
    await requestJson('/api/student-attendance', {
      method: 'POST',
      body: JSON.stringify(attendanceDetails)
    });
    showNotice('Attendance Marked Successfully!', false);
    await renderCurrentPage();
  } catch (error) {
    if (error.status === 401) {
      showLogin('Your session expired. Please sign in again.');
    } else {
      showNotice(error.message, true);
    }
  } finally {
    submitButton.disabled = false;
  }
}

// ================= 9. EVENT WIRING AND SESSION RESUME =================
// Delegate dynamic table and Add buttons from the main content area.
pageContent.addEventListener('click', function (event) {
  const button = event.target.closest('button[data-action]');
  if (!button) {
    return;
  }
  if (button.dataset.action === 'add-student') {
    openStudentDialog();
  } else if (button.dataset.action === 'remove-student') {
    removeStudent(button.dataset.roll);
  } else if (button.dataset.action === 'mark-attendance') {
    markAttendance(button.dataset.roll, button.dataset.status);
  } else if (button.dataset.action === 'open-leave') {
    openLeaveDialog();
  } else if (button.dataset.action === 'review-leave') {
    reviewLeaveApplication(button.dataset.leaveId, button.dataset.status);
  } else if (button.dataset.action === 'download-calendar') {
    downloadCalendarPdf();
  } else if (button.dataset.action === 'delete-old-records') {
    deleteOldRecords();
  }
});

// Handle dynamic attendance, leave, and calendar forms.
pageContent.addEventListener('submit', function (event) {
  if (event.target.id === 'selfAttendanceForm') {
    submitStudentAttendance(event);
  } else if (event.target.id === 'calendarFilterForm') {
    event.preventDefault();
    const fields = new FormData(event.target);
    calendarFromDate = fields.get('fromDate');
    calendarToDate = fields.get('toDate');
    calendarBranch = fields.get('branch');
    renderCurrentPage();
  }
});

// Handle navigation, login form, dialog controls, and logout actions.
mainNavigation.addEventListener('click', function (event) {
  const tab = event.target.closest('.nav-tab');
  if (tab && !tab.hidden) {
    navigateTo(tab.dataset.page, tab.dataset.branch || '');
  }
});
roleSelector.addEventListener('change', updateLoginFields);
loginForm.addEventListener('submit', submitLogin);
logoutButton.addEventListener('click', logout);
studentForm.addEventListener('submit', addStudent);
leaveForm.addEventListener('submit', submitLeaveApplication);
calendarButton.addEventListener('click', function () {
  if (session && session.role === 'admin') {
    navigateTo('calendar', '');
  }
});
document.querySelector('#closeDialogButton').addEventListener('click', function () { studentDialog.close(); });
document.querySelector('#cancelDialogButton').addEventListener('click', function () { studentDialog.close(); });
document.querySelector('#closeLeaveDialogButton').addEventListener('click', function () { leaveDialog.close(); });
document.querySelector('#cancelLeaveDialogButton').addEventListener('click', function () { leaveDialog.close(); });

// Restore a valid login after a page refresh, or return to the sign-in form.
async function resumeSession() {
  updateLoginFields();
  if (!token) {
    showLogin('');
    return;
  }
  try {
    const userSession = await requestJson('/api/me');
    if (userSession.role === 'teacher') {
      try {
        const location = await getBrowserLocation();
        validateBrowserLocation(location);
        const checkIn = await requestJson('/api/teacher-checkin', {
          method: 'POST',
          body: JSON.stringify(getLocationFields(location))
        });
        userSession.dailyCode = checkIn.dailyCode;
      } catch (error) {
        showDashboard(userSession);
        await renderCurrentPage();
        showNotice(error.message, true);
        return;
      }
    }
    showDashboard(userSession);
    await renderCurrentPage();
  } catch (error) {
    showLogin('Your session expired. Please sign in again.');
  }
}

resumeSession();
