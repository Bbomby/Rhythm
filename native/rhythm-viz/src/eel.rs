//! A small, fast implementation of the NS-EEL2 expression language used by
//! MilkDrop presets (per-frame / per-pixel / custom wave & shape code).
//!
//! Source text is parsed once into a compact expression tree whose variables
//! are resolved to slot indices, so evaluation is just a tree walk over `f64`s
//! with no hashing or allocation.

use std::collections::HashMap;

const CLOSE_FACT: f64 = 0.00001;
const MEM_BLOCK: usize = 65536;
/// Upper bound for megabuf / gmegabuf (entries). EEL2 allows 8M; we cap lower on mobile.
pub const MEM_MAX: usize = 1 << 20;
const LOOP_MAX: i64 = 65536;

#[inline]
fn truthy(v: f64) -> bool {
    v.abs() >= CLOSE_FACT
}

/// Lazily allocated paged memory (megabuf / gmegabuf).
#[derive(Default, Clone)]
pub struct Memory {
    pages: Vec<Option<Box<[f64]>>>,
}

impl Memory {
    #[inline]
    fn idx(v: f64) -> Option<usize> {
        let i = (v + CLOSE_FACT).floor();
        if i < 0.0 || i >= MEM_MAX as f64 || i.is_nan() {
            None
        } else {
            Some(i as usize)
        }
    }
    pub fn get(&self, at: f64) -> f64 {
        match Self::idx(at) {
            Some(i) => match self.pages.get(i / MEM_BLOCK) {
                Some(Some(p)) => p[i % MEM_BLOCK],
                _ => 0.0,
            },
            None => 0.0,
        }
    }
    pub fn set(&mut self, at: f64, v: f64) -> f64 {
        if let Some(i) = Self::idx(at) {
            let page = i / MEM_BLOCK;
            if self.pages.len() <= page {
                self.pages.resize(page + 1, None);
            }
            let p = self.pages[page].get_or_insert_with(|| vec![0.0; MEM_BLOCK].into_boxed_slice());
            p[i % MEM_BLOCK] = v;
        }
        v
    }
    pub fn clear(&mut self) {
        self.pages.clear();
    }
}

/// State shared by every context of a running preset (EEL2 `regNN` and `gmegabuf`).
#[derive(Clone)]
pub struct Globals {
    pub regs: [f64; 100],
    pub gmem: Memory,
    rng: u64,
}

impl Default for Globals {
    fn default() -> Self {
        Globals { regs: [0.0; 100], gmem: Memory::default(), rng: 0x9E37_79B9_7F4A_7C15 }
    }
}

impl Globals {
    pub fn seed(&mut self, s: u64) {
        self.rng = s | 1;
    }
    #[inline]
    fn next_rand(&mut self) -> f64 {
        // xorshift64*
        let mut x = self.rng;
        x ^= x >> 12;
        x ^= x << 25;
        x ^= x >> 27;
        self.rng = x;
        ((x.wrapping_mul(0x2545_F491_4F6C_DD1D) >> 11) as f64) / ((1u64 << 53) as f64)
    }
}

/// A variable namespace + local megabuf. Variable names map to fixed slots.
#[derive(Default, Clone)]
pub struct Context {
    pub vars: Vec<f64>,
    names: HashMap<String, u32>,
    pub mem: Memory,
}

impl Context {
    pub fn new() -> Self {
        Self::default()
    }
    /// Returns the slot for `name`, creating it (initialised to 0) if needed.
    pub fn slot(&mut self, name: &str) -> u32 {
        let lname = name.to_ascii_lowercase();
        if let Some(&s) = self.names.get(&lname) {
            return s;
        }
        let s = self.vars.len() as u32;
        self.vars.push(0.0);
        self.names.insert(lname, s);
        s
    }
    pub fn get(&self, name: &str) -> Option<f64> {
        self.names.get(&name.to_ascii_lowercase()).map(|&s| self.vars[s as usize])
    }
    #[inline]
    pub fn set_slot(&mut self, s: u32, v: f64) {
        self.vars[s as usize] = v;
    }
    #[inline]
    pub fn get_slot(&self, s: u32) -> f64 {
        self.vars[s as usize]
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
enum BinOp {
    Add,
    Sub,
    Mul,
    Div,
    Mod,
    Pow,
    BitOr,
    BitAnd,
    BitXor,
    Shl,
    Shr,
    Eq,
    Ne,
    Lt,
    Gt,
    Le,
    Ge,
}

#[derive(Debug, Clone, Copy)]
enum Func1 {
    Sin,
    Cos,
    Tan,
    Asin,
    Acos,
    Atan,
    Sqr,
    Sqrt,
    Exp,
    Log,
    Log10,
    Abs,
    Sign,
    Int,
    Floor,
    Ceil,
    InvSqrt,
    Bnot,
    Rand,
    Mem,
    GMem,
    Freembuf,
}

#[derive(Debug, Clone, Copy)]
enum Func2 {
    Atan2,
    Pow,
    Min,
    Max,
    Above,
    Below,
    Equal,
    Sigmoid,
    Fmod,
}

#[derive(Debug, Clone)]
enum Target {
    Var(u32),
    Reg(u8),
    Mem(Box<Node>),
    GMem(Box<Node>),
}

#[derive(Debug, Clone)]
enum Node {
    Const(f64),
    Var(u32),
    Reg(u8),
    Neg(Box<Node>),
    Not(Box<Node>),
    Bin(BinOp, Box<Node>, Box<Node>),
    And(Box<Node>, Box<Node>),
    Or(Box<Node>, Box<Node>),
    Assign(Target, Box<Node>),
    AssignOp(BinOp, Target, Box<Node>),
    F1(Func1, Box<Node>),
    F2(Func2, Box<Node>, Box<Node>),
    If(Box<Node>, Box<Node>, Box<Node>),
    Seq(Vec<Node>),
    Loop(Box<Node>, Box<Node>),
    While(Box<Node>),
    MemCpy(Box<Node>, Box<Node>, Box<Node>),
    MemSet(Box<Node>, Box<Node>, Box<Node>),
}

/// Runtime environment for executing a program.
pub struct Env<'a> {
    pub ctx: &'a mut Context,
    pub g: &'a mut Globals,
}

impl Node {
    #[inline]
    fn eval(&self, e: &mut Env) -> f64 {
        match self {
            Node::Const(c) => *c,
            Node::Var(s) => e.ctx.vars[*s as usize],
            Node::Reg(r) => e.g.regs[*r as usize],
            Node::Neg(a) => -a.eval(e),
            Node::Not(a) => {
                if truthy(a.eval(e)) {
                    0.0
                } else {
                    1.0
                }
            }
            Node::Bin(op, a, b) => {
                let x = a.eval(e);
                let y = b.eval(e);
                binop(*op, x, y)
            }
            Node::And(a, b) => {
                if truthy(a.eval(e)) && truthy(b.eval(e)) {
                    1.0
                } else {
                    0.0
                }
            }
            Node::Or(a, b) => {
                if truthy(a.eval(e)) || truthy(b.eval(e)) {
                    1.0
                } else {
                    0.0
                }
            }
            Node::Assign(t, v) => {
                let v = v.eval(e);
                store(t, v, e)
            }
            Node::AssignOp(op, t, v) => {
                let rhs = v.eval(e);
                let cur = load(t, e);
                store(t, binop(*op, cur, rhs), e)
            }
            Node::F1(f, a) => {
                let x = a.eval(e);
                func1(*f, x, e)
            }
            Node::F2(f, a, b) => {
                let x = a.eval(e);
                let y = b.eval(e);
                func2(*f, x, y)
            }
            Node::If(c, a, b) => {
                if truthy(c.eval(e)) {
                    a.eval(e)
                } else {
                    b.eval(e)
                }
            }
            Node::Seq(v) => {
                let mut r = 0.0;
                for n in v {
                    r = n.eval(e);
                }
                r
            }
            Node::Loop(n, body) => {
                let cnt = (n.eval(e) as i64).clamp(0, LOOP_MAX);
                let mut r = 0.0;
                for _ in 0..cnt {
                    r = body.eval(e);
                }
                r
            }
            Node::While(body) => {
                let mut i = 0;
                let mut r;
                loop {
                    r = body.eval(e);
                    i += 1;
                    if !truthy(r) || i >= LOOP_MAX {
                        break;
                    }
                }
                r
            }
            Node::MemCpy(d, s, l) => {
                let dst = d.eval(e);
                let src = s.eval(e);
                let len = (l.eval(e) as i64).clamp(0, MEM_MAX as i64);
                if dst < src {
                    for i in 0..len {
                        let v = e.ctx.mem.get(src + i as f64);
                        e.ctx.mem.set(dst + i as f64, v);
                    }
                } else {
                    for i in (0..len).rev() {
                        let v = e.ctx.mem.get(src + i as f64);
                        e.ctx.mem.set(dst + i as f64, v);
                    }
                }
                dst
            }
            Node::MemSet(d, v, l) => {
                let dst = d.eval(e);
                let val = v.eval(e);
                let len = (l.eval(e) as i64).clamp(0, MEM_MAX as i64);
                for i in 0..len {
                    e.ctx.mem.set(dst + i as f64, val);
                }
                dst
            }
        }
    }
}

#[inline]
fn load(t: &Target, e: &mut Env) -> f64 {
    match t {
        Target::Var(s) => e.ctx.vars[*s as usize],
        Target::Reg(r) => e.g.regs[*r as usize],
        Target::Mem(i) => {
            let i = i.eval(e);
            e.ctx.mem.get(i)
        }
        Target::GMem(i) => {
            let i = i.eval(e);
            e.g.gmem.get(i)
        }
    }
}

#[inline]
fn store(t: &Target, v: f64, e: &mut Env) -> f64 {
    match t {
        Target::Var(s) => {
            e.ctx.vars[*s as usize] = v;
            v
        }
        Target::Reg(r) => {
            e.g.regs[*r as usize] = v;
            v
        }
        Target::Mem(i) => {
            let i = i.eval(e);
            e.ctx.mem.set(i, v)
        }
        Target::GMem(i) => {
            let i = i.eval(e);
            e.g.gmem.set(i, v)
        }
    }
}

#[inline]
fn to_i(v: f64) -> i64 {
    if v.is_finite() {
        v as i64
    } else {
        0
    }
}

#[inline]
fn binop(op: BinOp, x: f64, y: f64) -> f64 {
    match op {
        BinOp::Add => x + y,
        BinOp::Sub => x - y,
        BinOp::Mul => x * y,
        BinOp::Div => {
            if y == 0.0 {
                0.0
            } else {
                x / y
            }
        }
        BinOp::Mod => {
            let b = to_i(y).abs();
            if b == 0 {
                0.0
            } else {
                (to_i(x).abs() % b) as f64
            }
        }
        BinOp::Pow => pow(x, y),
        BinOp::BitOr => (to_i(x) | to_i(y)) as f64,
        BinOp::BitAnd => (to_i(x) & to_i(y)) as f64,
        BinOp::BitXor => (to_i(x) ^ to_i(y)) as f64,
        BinOp::Shl => (to_i(x).wrapping_shl(to_i(y).clamp(0, 63) as u32)) as f64,
        BinOp::Shr => (to_i(x).wrapping_shr(to_i(y).clamp(0, 63) as u32)) as f64,
        BinOp::Eq => ((x - y).abs() < CLOSE_FACT) as i32 as f64,
        BinOp::Ne => ((x - y).abs() >= CLOSE_FACT) as i32 as f64,
        BinOp::Lt => (x < y) as i32 as f64,
        BinOp::Gt => (x > y) as i32 as f64,
        BinOp::Le => (x <= y) as i32 as f64,
        BinOp::Ge => (x >= y) as i32 as f64,
    }
}

#[inline]
fn pow(x: f64, y: f64) -> f64 {
    let r = x.powf(y);
    if r.is_nan() {
        0.0
    } else {
        r
    }
}

#[inline]
fn func1(f: Func1, x: f64, e: &mut Env) -> f64 {
    match f {
        Func1::Sin => x.sin(),
        Func1::Cos => x.cos(),
        Func1::Tan => x.tan(),
        Func1::Asin => x.clamp(-1.0, 1.0).asin(),
        Func1::Acos => x.clamp(-1.0, 1.0).acos(),
        Func1::Atan => x.atan(),
        Func1::Sqr => x * x,
        Func1::Sqrt => x.abs().sqrt(),
        Func1::Exp => x.exp(),
        Func1::Log => {
            if x > 0.0 {
                x.ln()
            } else {
                0.0
            }
        }
        Func1::Log10 => {
            if x > 0.0 {
                x.log10()
            } else {
                0.0
            }
        }
        Func1::Abs => x.abs(),
        Func1::Sign => {
            if x > 0.0 {
                1.0
            } else if x < 0.0 {
                -1.0
            } else {
                0.0
            }
        }
        Func1::Int => x.trunc(),
        Func1::Floor => x.floor(),
        Func1::Ceil => x.ceil(),
        Func1::InvSqrt => {
            let a = x.abs();
            if a == 0.0 {
                0.0
            } else {
                1.0 / a.sqrt()
            }
        }
        Func1::Bnot => (!truthy(x)) as i32 as f64,
        Func1::Rand => {
            let r = e.g.next_rand();
            if x < 1.0 {
                r * x.max(0.0)
            } else {
                (r * x.floor()).floor()
            }
        }
        Func1::Mem => e.ctx.mem.get(x),
        Func1::GMem => e.g.gmem.get(x),
        Func1::Freembuf => x,
    }
}

#[inline]
fn func2(f: Func2, x: f64, y: f64) -> f64 {
    match f {
        Func2::Atan2 => x.atan2(y),
        Func2::Pow => pow(x, y),
        Func2::Min => x.min(y),
        Func2::Max => x.max(y),
        Func2::Above => (x > y) as i32 as f64,
        Func2::Below => (x < y) as i32 as f64,
        Func2::Equal => ((x - y).abs() < CLOSE_FACT) as i32 as f64,
        Func2::Sigmoid => {
            let t = 1.0 + (-x * y).exp();
            if t.abs() > 0.00001 {
                1.0 / t
            } else {
                0.0
            }
        }
        Func2::Fmod => {
            if y == 0.0 {
                0.0
            } else {
                x % y
            }
        }
    }
}

/// A compiled program. Executing an empty program is a no-op.
#[derive(Clone, Default)]
pub struct Program {
    root: Option<Node>,
}

impl Program {
    pub fn is_empty(&self) -> bool {
        self.root.is_none()
    }
    #[inline]
    pub fn run(&self, ctx: &mut Context, g: &mut Globals) -> f64 {
        match &self.root {
            Some(n) => n.eval(&mut Env { ctx, g }),
            None => 0.0,
        }
    }
}

#[derive(Debug, Clone)]
pub struct CompileError {
    pub msg: String,
    pub pos: usize,
}

impl std::fmt::Display for CompileError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{} (at char {})", self.msg, self.pos)
    }
}

// ---------------------------------------------------------------- lexer

#[derive(Debug, Clone, PartialEq)]
enum Tok {
    Num(f64),
    Ident(String),
    Op(&'static str),
    End,
}

const OPS: [&str; 34] = [
    "<<=", ">>=", "===", "!==", "==", "!=", "<=", ">=", "&&", "||", "+=", "-=", "*=", "/=", "%=", "^=",
    "|=", "&=", "<<", ">>", "+", "-", "*", "/", "%", "^", "|", "&", "~", "!", "=", "<", ">", "?",
];
const PUNCT: [&str; 6] = [":", ";", ",", "(", ")", "["];

fn strip_comments(src: &str) -> String {
    let b = src.as_bytes();
    let mut out = String::with_capacity(src.len());
    let mut i = 0;
    while i < b.len() {
        if b[i] == b'/' && i + 1 < b.len() && b[i + 1] == b'/' {
            while i < b.len() && b[i] != b'\n' {
                i += 1;
            }
        } else if b[i] == b'/' && i + 1 < b.len() && b[i + 1] == b'*' {
            i += 2;
            while i + 1 < b.len() && !(b[i] == b'*' && b[i + 1] == b'/') {
                i += 1;
            }
            i += 2;
            out.push(' ');
        } else {
            out.push(b[i] as char);
            i += 1;
        }
    }
    out
}

fn lex(src: &str) -> Result<Vec<(Tok, usize)>, CompileError> {
    let s = strip_comments(src);
    let b = s.as_bytes();
    let mut i = 0;
    let mut toks = Vec::new();
    'outer: while i < b.len() {
        let c = b[i];
        if c.is_ascii_whitespace() || c < 32 {
            i += 1;
            continue;
        }
        let start = i;
        if c.is_ascii_digit() || (c == b'.' && i + 1 < b.len() && b[i + 1].is_ascii_digit()) {
            while i < b.len() && (b[i].is_ascii_digit() || b[i] == b'.') {
                i += 1;
            }
            if i < b.len() && (b[i] == b'e' || b[i] == b'E') {
                let save = i;
                i += 1;
                if i < b.len() && (b[i] == b'+' || b[i] == b'-') {
                    i += 1;
                }
                if i < b.len() && b[i].is_ascii_digit() {
                    while i < b.len() && b[i].is_ascii_digit() {
                        i += 1;
                    }
                } else {
                    i = save;
                }
            }
            let text = &s[start..i];
            // tolerate things like "1.2.3" by parsing the longest valid prefix
            let v = text.parse::<f64>().unwrap_or_else(|_| {
                let mut t = text;
                while !t.is_empty() && t.parse::<f64>().is_err() {
                    t = &t[..t.len() - 1];
                }
                t.parse::<f64>().unwrap_or(0.0)
            });
            toks.push((Tok::Num(v), start));
            continue;
        }
        if c == b'$' {
            // $pi, $e, $phi, $xHEX, $'c'
            i += 1;
            if i < b.len() && b[i] == b'\'' {
                let v = if i + 1 < b.len() { b[i + 1] as f64 } else { 0.0 };
                i += 3;
                toks.push((Tok::Num(v), start));
                continue;
            }
            let ns = i;
            while i < b.len() && (b[i].is_ascii_alphanumeric() || b[i] == b'_') {
                i += 1;
            }
            let name = s[ns..i].to_ascii_lowercase();
            let v = match name.as_str() {
                "pi" => std::f64::consts::PI,
                "e" => std::f64::consts::E,
                "phi" => 1.618_033_988_749_895,
                n if n.starts_with('x') => i64::from_str_radix(&n[1..], 16).unwrap_or(0) as f64,
                _ => {
                    return Err(CompileError { msg: format!("unknown constant ${name}"), pos: start });
                }
            };
            toks.push((Tok::Num(v), start));
            continue;
        }
        if c.is_ascii_alphabetic() || c == b'_' {
            while i < b.len() && (b[i].is_ascii_alphanumeric() || b[i] == b'_' || b[i] == b'.') {
                i += 1;
            }
            toks.push((Tok::Ident(s[start..i].to_ascii_lowercase()), start));
            continue;
        }
        for op in OPS.iter() {
            if s[i..].starts_with(op) {
                i += op.len();
                toks.push((Tok::Op(op), start));
                continue 'outer;
            }
        }
        for p in PUNCT.iter().chain([&"]"]) {
            if s[i..].starts_with(p) {
                i += 1;
                toks.push((Tok::Op(p), start));
                continue 'outer;
            }
        }
        // unknown character (e.g. stray quote / backslash): skip like the original parser
        i += 1;
    }
    toks.push((Tok::End, b.len()));
    Ok(toks)
}

// ---------------------------------------------------------------- parser

struct Parser<'a> {
    toks: Vec<(Tok, usize)>,
    pos: usize,
    ctx: &'a mut Context,
}

impl<'a> Parser<'a> {
    fn peek(&self) -> &Tok {
        &self.toks[self.pos].0
    }
    fn at(&self) -> usize {
        self.toks[self.pos].1
    }
    fn is_op(&self, op: &str) -> bool {
        matches!(self.peek(), Tok::Op(o) if *o == op)
    }
    fn eat(&mut self, op: &str) -> bool {
        if self.is_op(op) {
            self.pos += 1;
            true
        } else {
            false
        }
    }
    fn expect(&mut self, op: &str) -> Result<(), CompileError> {
        if self.eat(op) {
            Ok(())
        } else {
            Err(self.err(&format!("expected '{op}'")))
        }
    }
    fn err(&self, m: &str) -> CompileError {
        CompileError { msg: format!("{m}, found {:?}", self.peek()), pos: self.at() }
    }

    /// statements separated by ';' (lenient: also accepts juxtaposed statements)
    fn statements(&mut self, stop: &[&str]) -> Result<Node, CompileError> {
        let mut v = Vec::new();
        loop {
            while self.eat(";") {}
            if matches!(self.peek(), Tok::End) || stop.iter().any(|s| self.is_op(s)) {
                break;
            }
            let before = self.pos;
            v.push(self.assignment()?);
            if self.pos == before {
                return Err(self.err("unexpected token"));
            }
            if !self.eat(";") {
                // lenient: next statement may start without a separator
                if matches!(self.peek(), Tok::End) || stop.iter().any(|s| self.is_op(s)) {
                    break;
                }
                match self.peek() {
                    Tok::Num(_) | Tok::Ident(_) => continue,
                    Tok::Op("(") | Tok::Op("-") | Tok::Op("!") | Tok::Op("+") => continue,
                    _ => return Err(self.err("expected ';'")),
                }
            }
        }
        Ok(match v.len() {
            0 => Node::Const(0.0),
            1 => v.pop().unwrap(),
            _ => Node::Seq(v),
        })
    }

    fn to_target(&self, n: Node) -> Result<Target, CompileError> {
        match n {
            Node::Var(s) => Ok(Target::Var(s)),
            Node::Reg(r) => Ok(Target::Reg(r)),
            Node::F1(Func1::Mem, i) => Ok(Target::Mem(i)),
            Node::F1(Func1::GMem, i) => Ok(Target::GMem(i)),
            _ => Err(self.err("left side of assignment is not assignable")),
        }
    }

    fn assignment(&mut self) -> Result<Node, CompileError> {
        let lhs = self.ternary()?;
        let op = match self.peek() {
            Tok::Op(o) => *o,
            _ => return Ok(lhs),
        };
        let bop = match op {
            "=" => None,
            "+=" => Some(BinOp::Add),
            "-=" => Some(BinOp::Sub),
            "*=" => Some(BinOp::Mul),
            "/=" => Some(BinOp::Div),
            "%=" => Some(BinOp::Mod),
            "^=" => Some(BinOp::Pow),
            "|=" => Some(BinOp::BitOr),
            "&=" => Some(BinOp::BitAnd),
            "<<=" => Some(BinOp::Shl),
            ">>=" => Some(BinOp::Shr),
            _ => return Ok(lhs),
        };
        self.pos += 1;
        let t = self.to_target(lhs)?;
        let rhs = self.assignment()?;
        Ok(match bop {
            None => Node::Assign(t, Box::new(rhs)),
            Some(b) => Node::AssignOp(b, t, Box::new(rhs)),
        })
    }

    fn ternary(&mut self) -> Result<Node, CompileError> {
        let c = self.logic_or()?;
        if self.eat("?") {
            let a = self.ternary_branch()?;
            let b = if self.eat(":") { self.ternary_branch()? } else { Node::Const(0.0) };
            return Ok(Node::If(Box::new(c), Box::new(a), Box::new(b)));
        }
        Ok(c)
    }
    fn ternary_branch(&mut self) -> Result<Node, CompileError> {
        self.assignment()
    }

    fn logic_or(&mut self) -> Result<Node, CompileError> {
        let mut l = self.logic_and()?;
        while self.eat("||") {
            let r = self.logic_and()?;
            l = Node::Or(Box::new(l), Box::new(r));
        }
        Ok(l)
    }
    fn logic_and(&mut self) -> Result<Node, CompileError> {
        let mut l = self.compare()?;
        while self.eat("&&") {
            let r = self.compare()?;
            l = Node::And(Box::new(l), Box::new(r));
        }
        Ok(l)
    }
    fn compare(&mut self) -> Result<Node, CompileError> {
        let mut l = self.bitwise()?;
        loop {
            let op = match self.peek() {
                Tok::Op("==") | Tok::Op("===") => BinOp::Eq,
                Tok::Op("!=") | Tok::Op("!==") => BinOp::Ne,
                Tok::Op("<") => BinOp::Lt,
                Tok::Op(">") => BinOp::Gt,
                Tok::Op("<=") => BinOp::Le,
                Tok::Op(">=") => BinOp::Ge,
                _ => break,
            };
            self.pos += 1;
            let r = self.bitwise()?;
            l = Node::Bin(op, Box::new(l), Box::new(r));
        }
        Ok(l)
    }
    fn bitwise(&mut self) -> Result<Node, CompileError> {
        let mut l = self.additive()?;
        loop {
            let op = match self.peek() {
                Tok::Op("|") => BinOp::BitOr,
                Tok::Op("&") => BinOp::BitAnd,
                Tok::Op("~") => BinOp::BitXor,
                _ => break,
            };
            self.pos += 1;
            let r = self.additive()?;
            l = Node::Bin(op, Box::new(l), Box::new(r));
        }
        Ok(l)
    }
    fn additive(&mut self) -> Result<Node, CompileError> {
        let mut l = self.multiplicative()?;
        loop {
            let op = match self.peek() {
                Tok::Op("+") => BinOp::Add,
                Tok::Op("-") => BinOp::Sub,
                _ => break,
            };
            self.pos += 1;
            let r = self.multiplicative()?;
            l = fold(Node::Bin(op, Box::new(l), Box::new(r)));
        }
        Ok(l)
    }
    fn multiplicative(&mut self) -> Result<Node, CompileError> {
        let mut l = self.modulo()?;
        loop {
            let op = match self.peek() {
                Tok::Op("*") => BinOp::Mul,
                Tok::Op("/") => BinOp::Div,
                _ => break,
            };
            self.pos += 1;
            let r = self.modulo()?;
            l = fold(Node::Bin(op, Box::new(l), Box::new(r)));
        }
        Ok(l)
    }
    fn modulo(&mut self) -> Result<Node, CompileError> {
        let mut l = self.power()?;
        loop {
            let op = match self.peek() {
                Tok::Op("%") => BinOp::Mod,
                Tok::Op("<<") => BinOp::Shl,
                Tok::Op(">>") => BinOp::Shr,
                _ => break,
            };
            self.pos += 1;
            let r = self.power()?;
            l = Node::Bin(op, Box::new(l), Box::new(r));
        }
        Ok(l)
    }
    fn power(&mut self) -> Result<Node, CompileError> {
        let l = self.unary()?;
        if self.eat("^") {
            let r = self.power()?; // right associative
            return Ok(fold(Node::Bin(BinOp::Pow, Box::new(l), Box::new(r))));
        }
        Ok(l)
    }
    fn unary(&mut self) -> Result<Node, CompileError> {
        if self.eat("-") {
            let a = self.unary()?;
            return Ok(match a {
                Node::Const(c) => Node::Const(-c),
                a => Node::Neg(Box::new(a)),
            });
        }
        if self.eat("+") {
            return self.unary();
        }
        if self.eat("!") {
            let a = self.unary()?;
            return Ok(Node::Not(Box::new(a)));
        }
        self.postfix()
    }
    fn postfix(&mut self) -> Result<Node, CompileError> {
        let mut n = self.primary()?;
        // x[i] => megabuf(x + i)
        while self.eat("[") {
            let idx = if self.is_op("]") { Node::Const(0.0) } else { self.statements(&["]"])? };
            self.expect("]")?;
            n = Node::F1(Func1::Mem, Box::new(Node::Bin(BinOp::Add, Box::new(n), Box::new(idx))));
        }
        Ok(n)
    }

    fn args(&mut self) -> Result<Vec<Node>, CompileError> {
        let mut a = Vec::new();
        if self.eat(")") {
            return Ok(a);
        }
        loop {
            a.push(self.statements(&[",", ")"])?);
            if self.eat(",") {
                continue;
            }
            self.expect(")")?;
            break;
        }
        Ok(a)
    }

    fn primary(&mut self) -> Result<Node, CompileError> {
        match self.peek().clone() {
            Tok::Num(v) => {
                self.pos += 1;
                Ok(Node::Const(v))
            }
            Tok::Op("(") => {
                self.pos += 1;
                let n = self.statements(&[")"])?;
                self.expect(")")?;
                Ok(n)
            }
            Tok::Ident(name) => {
                self.pos += 1;
                if self.eat("(") {
                    let a = self.args()?;
                    return self.call(&name, a);
                }
                if let Some(r) = reg_index(&name) {
                    return Ok(Node::Reg(r));
                }
                Ok(Node::Var(self.ctx.slot(&name)))
            }
            _ => Err(self.err("expected expression")),
        }
    }

    fn call(&mut self, name: &str, mut a: Vec<Node>) -> Result<Node, CompileError> {
        let n = a.len();
        let bad = |p: &Parser, want: usize| -> CompileError {
            CompileError { msg: format!("{name}() takes {want} argument(s), got {n}"), pos: p.at() }
        };
        macro_rules! f1 {
            ($f:expr) => {{
                if n != 1 {
                    return Err(bad(self, 1));
                }
                Ok(Node::F1($f, Box::new(a.pop().unwrap())))
            }};
        }
        macro_rules! f2 {
            ($f:expr) => {{
                if n != 2 {
                    return Err(bad(self, 2));
                }
                let y = a.pop().unwrap();
                let x = a.pop().unwrap();
                Ok(Node::F2($f, Box::new(x), Box::new(y)))
            }};
        }
        match name {
            "sin" => f1!(Func1::Sin),
            "cos" => f1!(Func1::Cos),
            "tan" => f1!(Func1::Tan),
            "asin" => f1!(Func1::Asin),
            "acos" => f1!(Func1::Acos),
            "atan" => f1!(Func1::Atan),
            "sqr" => f1!(Func1::Sqr),
            "sqrt" => f1!(Func1::Sqrt),
            "exp" => f1!(Func1::Exp),
            "log" => f1!(Func1::Log),
            "log10" => f1!(Func1::Log10),
            "abs" => f1!(Func1::Abs),
            "sign" => f1!(Func1::Sign),
            "int" => f1!(Func1::Int),
            "floor" => f1!(Func1::Floor),
            "ceil" => f1!(Func1::Ceil),
            "invsqrt" => f1!(Func1::InvSqrt),
            "bnot" => f1!(Func1::Bnot),
            "rand" => f1!(Func1::Rand),
            "megabuf" => f1!(Func1::Mem),
            "gmegabuf" => f1!(Func1::GMem),
            "freembuf" => f1!(Func1::Freembuf),
            "atan2" => f2!(Func2::Atan2),
            "pow" => f2!(Func2::Pow),
            "min" => f2!(Func2::Min),
            "max" => f2!(Func2::Max),
            "above" => f2!(Func2::Above),
            "below" => f2!(Func2::Below),
            "equal" => f2!(Func2::Equal),
            "sigmoid" => f2!(Func2::Sigmoid),
            "fmod" => f2!(Func2::Fmod),
            // legacy ns-eel internal operator names that some old presets call directly
            "_above" => f2!(Func2::Above),
            "_below" => f2!(Func2::Below),
            "_equal" => f2!(Func2::Equal),
            "_aboeq" | "_beleq" | "_noteq" | "_add" | "_sub" | "_mul" | "_div" | "_mod" => {
                if n != 2 {
                    return Err(bad(self, 2));
                }
                let y = a.pop().unwrap();
                let x = a.pop().unwrap();
                let op = match name {
                    "_aboeq" => BinOp::Ge,
                    "_beleq" => BinOp::Le,
                    "_noteq" => BinOp::Ne,
                    "_add" => BinOp::Add,
                    "_sub" => BinOp::Sub,
                    "_mul" => BinOp::Mul,
                    "_div" => BinOp::Div,
                    _ => BinOp::Mod,
                };
                Ok(Node::Bin(op, Box::new(x), Box::new(y)))
            }
            "_not" => f1!(Func1::Bnot),
            "_neg" => {
                if n != 1 {
                    return Err(bad(self, 1));
                }
                Ok(Node::Neg(Box::new(a.pop().unwrap())))
            }
            "_and" | "band" => {
                if n != 2 {
                    return Err(bad(self, 2));
                }
                let y = a.pop().unwrap();
                let x = a.pop().unwrap();
                Ok(Node::And(Box::new(x), Box::new(y)))
            }
            "_or" | "bor" => {
                if n != 2 {
                    return Err(bad(self, 2));
                }
                let y = a.pop().unwrap();
                let x = a.pop().unwrap();
                Ok(Node::Or(Box::new(x), Box::new(y)))
            }
            "if" | "_if" => {
                if n != 3 {
                    return Err(bad(self, 3));
                }
                let b = a.pop().unwrap();
                let t = a.pop().unwrap();
                let c = a.pop().unwrap();
                Ok(Node::If(Box::new(c), Box::new(t), Box::new(b)))
            }
            "exec2" | "exec3" => Ok(Node::Seq(a)),
            "loop" => {
                if n != 2 {
                    return Err(bad(self, 2));
                }
                let body = a.pop().unwrap();
                let cnt = a.pop().unwrap();
                Ok(Node::Loop(Box::new(cnt), Box::new(body)))
            }
            "while" => {
                if n != 1 {
                    return Err(bad(self, 1));
                }
                Ok(Node::While(Box::new(a.pop().unwrap())))
            }
            "assign" => {
                if n != 2 {
                    return Err(bad(self, 2));
                }
                let v = a.pop().unwrap();
                let t = self.to_target(a.pop().unwrap())?;
                Ok(Node::Assign(t, Box::new(v)))
            }
            "memcpy" | "memset" => {
                if n != 3 {
                    return Err(bad(self, 3));
                }
                let l = a.pop().unwrap();
                let s = a.pop().unwrap();
                let d = a.pop().unwrap();
                Ok(if name == "memcpy" {
                    Node::MemCpy(Box::new(d), Box::new(s), Box::new(l))
                } else {
                    Node::MemSet(Box::new(d), Box::new(s), Box::new(l))
                })
            }
            _ => Err(CompileError { msg: format!("unknown function {name}()"), pos: self.at() }),
        }
    }
}

fn reg_index(name: &str) -> Option<u8> {
    let rest = name.strip_prefix("reg")?;
    if rest.len() == 2 && rest.bytes().all(|c| c.is_ascii_digit()) {
        rest.parse::<u8>().ok()
    } else {
        None
    }
}

/// Constant-fold simple binary nodes.
fn fold(n: Node) -> Node {
    if let Node::Bin(op, a, b) = &n {
        if let (Node::Const(x), Node::Const(y)) = (a.as_ref(), b.as_ref()) {
            return Node::Const(binop(*op, *x, *y));
        }
    }
    n
}

/// Compile `src` against `ctx` (creating variable slots as needed).
pub fn compile(src: &str, ctx: &mut Context) -> Result<Program, CompileError> {
    if src.trim().is_empty() {
        return Ok(Program::default());
    }
    let toks = lex(src)?;
    let mut p = Parser { toks, pos: 0, ctx };
    let root = p.statements(&[])?;
    if !matches!(p.peek(), Tok::End) {
        return Err(p.err("trailing input"));
    }
    Ok(Program { root: Some(root) })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn run(src: &str) -> (f64, Context) {
        let mut c = Context::new();
        let mut g = Globals::default();
        let p = compile(src, &mut c).unwrap();
        let r = p.run(&mut c, &mut g);
        (r, c)
    }

    #[test]
    fn arithmetic_and_precedence() {
        assert_eq!(run("1+2*3").0, 7.0);
        assert_eq!(run("2^3^2").0, 512.0);
        assert_eq!(run("-2^2").0, 4.0);
        assert_eq!(run("7%3").0, 1.0);
        assert_eq!(run("1/0").0, 0.0);
        assert_eq!(run("x=3; y=x*2; y").0, 6.0);
        assert_eq!(run("x = 1 > 0 ? 5 : 6; x").0, 5.0);
    }

    #[test]
    fn functions_and_control() {
        assert_eq!(run("if(above(2,1), 10, 20)").0, 10.0);
        assert_eq!(run("i=0; loop(5, i+=1); i").0, 5.0);
        assert_eq!(run("i=0; while(i+=1; i<10); i").0, 10.0);
        assert_eq!(run("megabuf(10)=4; megabuf(10)").0, 4.0);
        assert_eq!(run("b=100; b[3]=7; megabuf(103)").0, 7.0);
        assert_eq!(run("reg05=2; reg05*3").0, 6.0);
        assert!((run("sqrt(-4)").0 - 2.0).abs() < 1e-9);
        assert_eq!(run("$pi > 3.14").0, 1.0);
    }

    #[test]
    fn lenient_milkdrop_style() {
        // lines joined without ';', comments, odd casing
        let (_, c) = run("Zoom = 1.01 // comment\n rot = 0.1\n q1=bass*2;");
        assert_eq!(c.get("zoom"), Some(1.01));
        assert_eq!(c.get("rot"), Some(0.1));
        let (r, _) = run("a = (b=2; b*3); a");
        assert_eq!(r, 6.0);
    }
}
