// ================= VARIABLES =================
let alarmTime = "";
let alarmPlaying = false;

let mathDone = false;
let movementDone = false;
let voiceDone = false;
let cameraDone = false;

let volumeInterval;

// MATH
let correctAnswer;
let questionCount = 0;
let totalQuestions = 5;

// MOVEMENT
let steps = 0;
let requiredSteps = 20;
let lastX=null, lastY=null, lastZ=null;

// ================= STATUS =================
function updateTaskStatus() {
  let statusHTML =
    "Tasks: " +
    (mathDone ? "Math ✔️" : "Math ❌") + " | " +
    (movementDone ? "Movement ✔️" : "Movement ❌") + " | " +
    (voiceDone ? "Voice ✔️" : "Voice ❌") + " | " +
    (cameraDone ? "Camera ✔️" : "Camera ❌");

  document.getElementById("status").innerHTML = statusHTML;
}

// ================= ALARM =================
function setAlarm() {
  alarmTime = document.getElementById("alarmTime").value.slice(0,5);
  document.getElementById("status").innerText = "Alarm set for " + alarmTime;
}

setInterval(() => {
  let now = new Date();
  let currentTime =
    now.getHours().toString().padStart(2,'0') + ":" +
    now.getMinutes().toString().padStart(2,'0');

  if (currentTime === alarmTime && !alarmPlaying) {
    startAlarm();
  }
}, 1000);

function startAlarm() {
  alarmPlaying = true;

  let sound = document.getElementById("alarmSound");

  sound.currentTime = 0;
  sound.loop = true;
  sound.volume = 0.3;

  sound.play().catch(() => {});

  // 🔥 Volume increase
  volumeInterval = setInterval(() => {
    if (sound.volume < 1) {
      sound.volume += 0.05;
    }
  }, 2000);

  // 🔥 Show tasks instantly
  document.getElementById("taskOptions").style.display = "flex";

  updateTaskStatus();
}

// ================= STOP BUTTON =================
function showTask() {
  document.getElementById("taskOptions").style.display = "flex";
}

// ================= CHECK =================
function checkAllTasks() {
  updateTaskStatus();

  if (mathDone && movementDone && voiceDone && cameraDone) {
    stopAlarm();
  }
}

// ================= STOP ALARM =================
function stopAlarm() {
  let sound = document.getElementById("alarmSound");

  sound.pause();
  sound.currentTime = 0;

  clearInterval(volumeInterval);

  document.getElementById("status").innerText =
    "🔥 All Tasks Completed! You are Awake!";

  alarmPlaying = false;
}

// ================= MATH =================
// ================= MATH =================
function startMathTask() {
  document.getElementById("taskBox").style.display = "block";

  questionCount = 0;   // counts ONLY correct answers
  mathDone = false;

  nextQuestion();
}

function nextQuestion() {
  if (questionCount === totalQuestions) {
    mathDone = true;
    updateTaskStatus();

    document.getElementById("question").innerText =
      "✅ All 5 Questions Completed!";

    alert("🧠 Math Task Completed!");

    checkAllTasks();
    return;
  }

  let a = Math.floor(Math.random() * 20);
  let b = Math.floor(Math.random() * 20);

  correctAnswer = a + b;

  document.getElementById("question").innerText =
    `Q${questionCount + 1}: ${a} + ${b}`;
}

function checkAnswer() {
  let ans = document.getElementById("answer").value;

  if (ans === "") {
    alert("⚠️ Enter answer first!");
    return;
  }

  if (parseInt(ans) === correctAnswer) {
    questionCount++;  // ✅ only correct answers counted

    document.getElementById("answer").value = "";

    nextQuestion();
  } else {
    alert("❌ Wrong answer! Try again");

    // ❌ DO NOT increase questionCount
    // Same question remains
  }
}

// ================= MOVEMENT =================

// function startMovementTask() {
//   document.getElementById("movementBox").style.display = "block";

//   steps = 0;
//   movementDone = false;

//   document.getElementById("steps").innerText =
//     "0 / " + requiredSteps;

//   requestMotionPermission();
// }

// // 🔥 HANDLE PERMISSION (IMPORTANT FOR MOBILE)
// function requestMotionPermission() {
//   if (typeof DeviceMotionEvent.requestPermission === "function") {
//     DeviceMotionEvent.requestPermission()
//       .then(response => {
//         if (response === "granted") {
//           window.addEventListener("devicemotion", trackMovement);
//         } else {
//           alert("❌ Motion permission denied!");
//         }
//       })
//       .catch(console.error);
//   } else {
//     window.addEventListener("devicemotion", trackMovement);
//   }
// }

// ================= MOVEMENT =================
let motionStarted = false;

function startMovementTask() {
  document.getElementById("movementBox").style.display = "block";

  steps = 0;
  movementDone = false;

  document.getElementById("steps").innerText =
    "0 / " + requiredSteps;

  alert("🚶 Move your phone!");

  requestMotionPermission();
}

// 🔥 IMPORTANT: Permission handling
function requestMotionPermission() {
  if (typeof DeviceMotionEvent.requestPermission === "function") {
    DeviceMotionEvent.requestPermission()
      .then(response => {
        if (response === "granted") {
          startSensor();
        } else {
          alert("❌ Motion permission denied");
        }
      })
      .catch(console.error);
  } else {
    startSensor();
  }
}

// 🔥 Start sensor after user interaction
function startSensor() {
  if (!motionStarted) {
    window.addEventListener("devicemotion", trackMovement);
    motionStarted = true;
  }
}

// 🔥 MORE STABLE MOVEMENT LOGIC
function trackMovement(e) {
  let acc = e.accelerationIncludingGravity;
  if (!acc) return;

  let x = acc.x || 0;
  let y = acc.y || 0;
  let z = acc.z || 0;

  // 🔥 use absolute movement strength
  let movement = Math.sqrt(x*x + y*y + z*z);

  // lower threshold = more sensitive
  if (movement > 10) {
    steps++;

    document.getElementById("steps").innerText =
      steps + " / " + requiredSteps;

    // vibration feedback (mobile feel)
    if (navigator.vibrate) navigator.vibrate(30);

    if (steps >= requiredSteps) {
      movementDone = true;
      updateTaskStatus();

      alert("🚶 Movement Task Done!");

      window.removeEventListener("devicemotion", trackMovement);
      motionStarted = false;

      checkAllTasks();
    }
  }
}

// 🔥 BETTER MOVEMENT LOGIC
function trackMovement(e) {
  let acc = e.accelerationIncludingGravity;
  if (!acc) return;

  let x = acc.x || 0;
  let y = acc.y || 0;
  let z = acc.z || 0;

  // 🔥 Calculate total movement force
  let magnitude = Math.sqrt(x*x + y*y + z*z);

  // Threshold (adjusted for better accuracy)
  if (magnitude > 15) {
    steps++;

    document.getElementById("steps").innerText =
      steps + " / " + requiredSteps;

    // 🔥 vibration feedback (premium feel)
    if (navigator.vibrate) navigator.vibrate(50);

    if (steps >= requiredSteps) {
      movementDone = true;
      updateTaskStatus();

      alert("🚶 Movement Done!");

      window.removeEventListener("devicemotion", trackMovement);
      checkAllTasks();
    }
  }
}

// ================= VOICE =================
function startVoiceTask() {
  let recognition = new (window.SpeechRecognition || window.webkitSpeechRecognition)();

  recognition.onresult = e => {
    let text = e.results[0][0].transcript.toLowerCase();

    let valid = ["i am awake", "wake up", "i woke up"];

    if (valid.some(v => text.includes(v))) {
      voiceDone = true;
      updateTaskStatus();
      alert("🎤 Voice Done!");
      checkAllTasks();
    } else {
      alert("❌ Try again");
    }
  };

  recognition.start();
}

// ================= CAMERA =================
function startCameraTask() {
  let video = document.getElementById("camera");

  document.getElementById("captureBtn").style.display = "block";

  navigator.mediaDevices.getUserMedia({ video: true })
    .then(stream => {
      video.srcObject = stream;
      video.style.display = "block";
    })
    .catch(() => alert("Camera permission needed"));
}

function captureImage() {
  let video = document.getElementById("camera");

  let canvas = document.createElement("canvas");
  canvas.width = video.videoWidth;
  canvas.height = video.videoHeight;

  let ctx = canvas.getContext("2d");
  ctx.drawImage(video, 0, 0);

  cameraDone = true;
  updateTaskStatus();

  alert("📷 Captured!");
  checkAllTasks();
}

// ================= SNOOZE =================
function snoozeAlarm() {
  let now = new Date();
  now.setMinutes(now.getMinutes() + 1);

  alarmTime = now.toTimeString().slice(0,5);

  let sound = document.getElementById("alarmSound");
  sound.pause();

  clearInterval(volumeInterval);

  alarmPlaying = false;

  alert("😴 Snoozed for 1 min");
}