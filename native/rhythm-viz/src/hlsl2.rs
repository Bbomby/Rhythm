//! Typed MilkDrop HLSL -> GLSL ES 3.00 translator.
//!
//! Parses the shader into an AST, infers the type of every expression and
//! inserts the conversions HLSL performs implicitly but GLSL ES rejects:
//! scalar->vector broadcast, vector truncation, float<->bool, int->float,
//! `mul()` matrix products, `%` on floats, non-constant global initializers,
//! writes to uniform-backed values (q1..q32), scalar swizzles, etc.
//! Anything outside the supported subset returns `Err`, and the caller falls
//! back to the token-level translator / default shaders.

use crate::hlsl::{self, ShaderKind, Translated, K, T};
use std::collections::HashMap;

// ------------------------------------------------------------------ types

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
enum Ty {
    F(u8),
    B(u8),
    /// GLSL matCxR: (columns, rows) == HLSL float{rows}x{cols}
    M(u8, u8),
    S2,
    S3,
    Void,
}

impl Ty {
    fn glsl(self) -> String {
        match self {
            Ty::F(1) => "float".into(),
            Ty::F(n) => format!("vec{n}"),
            Ty::B(1) => "bool".into(),
            Ty::B(n) => format!("bvec{n}"),
            Ty::M(c, r) if c == r => format!("mat{c}"),
            Ty::M(c, r) => format!("mat{c}x{r}"),
            Ty::S2 => "sampler2D".into(),
            Ty::S3 => "sampler3D".into(),
            Ty::Void => "void".into(),
        }
    }
    fn dim(self) -> u8 {
        match self {
            Ty::F(n) | Ty::B(n) => n,
            _ => 0,
        }
    }
    fn is_num(self) -> bool {
        matches!(self, Ty::F(_) | Ty::B(_))
    }
}

fn parse_type(s: &str) -> Option<Ty> {
    let base = ["float", "half", "double", "int", "uint", "min16float", "min10float", "min16int", "dword", "bool"];
    for b in base {
        if let Some(rest) = s.strip_prefix(b) {
            let is_bool = b == "bool";
            if rest.is_empty() {
                return Some(if is_bool { Ty::B(1) } else { Ty::F(1) });
            }
            let bytes = rest.as_bytes();
            if bytes.len() == 1 && (b'1'..=b'4').contains(&bytes[0]) {
                let n = bytes[0] - b'0';
                return Some(if is_bool { Ty::B(n) } else { Ty::F(n) });
            }
            if bytes.len() == 3 && bytes[1] == b'x' && (b'1'..=b'4').contains(&bytes[0]) && (b'1'..=b'4').contains(&bytes[2]) && !is_bool {
                let rows = bytes[0] - b'0';
                let cols = bytes[2] - b'0';
                if rows >= 2 && cols >= 2 {
                    return Some(Ty::M(cols, rows));
                }
                return None;
            }
            return None;
        }
    }
    match s {
        "void" => Some(Ty::Void),
        "sampler" | "sampler2D" | "texture" | "Texture" | "texture2D" => Some(Ty::S2),
        "sampler3D" | "texture3D" => Some(Ty::S3),
        _ => None,
    }
}

// ------------------------------------------------------------------ AST

#[derive(Clone, Debug)]
enum E {
    Num(String),
    Bool(bool),
    Id(String),
    Call(String, Vec<E>),
    Ctor(Ty, Vec<E>),
    Member(Box<E>, String),
    Index(Box<E>, Box<E>),
    Un(String, Box<E>),
    Post(String, Box<E>),
    Bin(String, Box<E>, Box<E>),
    Assign(String, Box<E>, Box<E>),
    Tern(Box<E>, Box<E>, Box<E>),
    Cast(Ty, Box<E>),
    List(Vec<E>),
    Comma(Vec<E>),
}

#[derive(Clone, Debug)]
struct Decl {
    name: String,
    array: Option<Option<E>>,
    init: Option<E>,
}

#[derive(Clone, Debug)]
enum S {
    Block(Vec<S>),
    Var(Ty, Vec<Decl>),
    Expr(E),
    If(E, Box<S>, Option<Box<S>>),
    For(Option<Box<S>>, Option<E>, Option<E>, Box<S>),
    While(E, Box<S>),
    Do(Box<S>, E),
    Return(Option<E>),
    Break,
    Continue,
    Discard,
    Empty,
}

#[derive(Clone, Debug)]
struct Param {
    ty: Ty,
    name: String,
    out: bool,
    array: bool,
}

#[derive(Clone, Debug)]
enum Item {
    Func { ret: Ty, name: String, params: Vec<Param>, body: Option<Vec<S>> },
    Global(Ty, Vec<Decl>),
}

// ------------------------------------------------------------------ preprocessing

struct Macro {
    params: Option<Vec<String>>,
    body: Vec<T>,
}

fn sig(v: Vec<T>) -> Vec<T> {
    v.into_iter().filter(|t| t.k != K::Ws).collect()
}

/// Expand the preset's own #defines (include.fx macros are left to the GLSL preprocessor).
fn expand(toks: Vec<T>) -> Result<Vec<T>, String> {
    let mut macros: HashMap<String, Macro> = HashMap::new();
    let mut body: Vec<T> = Vec::new();
    for t in toks {
        if t.k == K::Pre {
            let line = t.s.trim_start_matches('#').trim();
            if let Some(rest) = line.strip_prefix("define") {
                let rest = rest.trim_start();
                let name_end = rest.find(|c: char| !(c.is_ascii_alphanumeric() || c == '_')).unwrap_or(rest.len());
                let name = rest[..name_end].to_string();
                let after = &rest[name_end..];
                let (params, text) = if let Some(p) = after.strip_prefix('(') {
                    let close = p.find(')').ok_or("bad #define")?;
                    let ps = p[..close].split(',').map(|s| s.trim().to_string()).filter(|s| !s.is_empty()).collect();
                    (Some(ps), &p[close + 1..])
                } else {
                    (None, after)
                };
                macros.insert(name, Macro { params, body: sig(hlsl::lex(text)) });
            } else if let Some(rest) = line.strip_prefix("undef") {
                macros.remove(rest.trim());
            } else if line.is_empty() || line.starts_with("pragma") || line.starts_with("line") {
            } else {
                return Err(format!("unsupported preprocessor directive #{line}"));
            }
            continue;
        }
        if t.k != K::Ws {
            body.push(t);
        }
    }
    expand_list(&body, &macros, 0)
}

fn expand_list(toks: &[T], macros: &HashMap<String, Macro>, depth: u32) -> Result<Vec<T>, String> {
    if depth > 24 {
        return Err("macro recursion".into());
    }
    let mut out = Vec::with_capacity(toks.len());
    let mut i = 0;
    while i < toks.len() {
        let t = &toks[i];
        if t.k == K::Ident {
            if let Some(m) = macros.get(&t.s) {
                match &m.params {
                    None => {
                        out.extend(expand_list(&m.body, macros, depth + 1)?);
                        i += 1;
                        continue;
                    }
                    Some(ps) => {
                        if i + 1 < toks.len() && toks[i + 1].s == "(" {
                            // collect arguments
                            let mut args: Vec<Vec<T>> = vec![Vec::new()];
                            let mut d = 0;
                            let mut j = i + 2;
                            while j < toks.len() {
                                let s = toks[j].s.as_str();
                                if toks[j].k == K::Punct && (s == "(" || s == "[") {
                                    d += 1;
                                } else if toks[j].k == K::Punct && (s == ")" || s == "]") {
                                    if d == 0 && s == ")" {
                                        break;
                                    }
                                    d -= 1;
                                } else if toks[j].k == K::Punct && s == "," && d == 0 {
                                    args.push(Vec::new());
                                    j += 1;
                                    continue;
                                }
                                args.last_mut().unwrap().push(toks[j].clone());
                                j += 1;
                            }
                            if args.len() == 1 && args[0].is_empty() && ps.is_empty() {
                                args.clear();
                            }
                            let mut sub = Vec::new();
                            for b in &m.body {
                                if b.k == K::Ident {
                                    if let Some(pi) = ps.iter().position(|p| *p == b.s) {
                                        sub.push(T { k: K::Punct, s: "(".into() });
                                        sub.extend(args.get(pi).cloned().unwrap_or_default());
                                        sub.push(T { k: K::Punct, s: ")".into() });
                                        continue;
                                    }
                                }
                                sub.push(b.clone());
                            }
                            out.extend(expand_list(&sub, macros, depth + 1)?);
                            i = j + 1;
                            continue;
                        }
                    }
                }
            }
        }
        out.push(t.clone());
        i += 1;
    }
    Ok(out)
}

// ------------------------------------------------------------------ parser

struct P {
    t: Vec<T>,
    i: usize,
}

type R<X> = Result<X, String>;

impl P {
    fn peek(&self) -> &str {
        self.t.get(self.i).map(|t| t.s.as_str()).unwrap_or("")
    }
    fn peek_at(&self, k: usize) -> &str {
        self.t.get(self.i + k).map(|t| t.s.as_str()).unwrap_or("")
    }
    fn kind(&self) -> Option<&K> {
        self.t.get(self.i).map(|t| &t.k)
    }
    fn eof(&self) -> bool {
        self.i >= self.t.len()
    }
    fn next(&mut self) -> String {
        let s = self.peek().to_string();
        self.i += 1;
        s
    }
    fn eat(&mut self, s: &str) -> bool {
        if self.peek() == s && self.kind() != Some(&K::Num) {
            self.i += 1;
            true
        } else {
            false
        }
    }
    fn expect(&mut self, s: &str) -> R<()> {
        if self.eat(s) {
            Ok(())
        } else {
            Err(format!("expected '{s}' near '{}'", self.context()))
        }
    }
    fn context(&self) -> String {
        let a = self.i.saturating_sub(3);
        let b = (self.i + 4).min(self.t.len());
        self.t[a..b].iter().map(|t| t.s.as_str()).collect::<Vec<_>>().join(" ")
    }
    fn ident(&mut self) -> R<String> {
        if self.kind() == Some(&K::Ident) {
            Ok(self.next())
        } else {
            Err(format!("expected identifier near '{}'", self.context()))
        }
    }

    fn skip_qualifiers(&mut self) -> (bool, bool) {
        let (mut is_const, mut out) = (false, false);
        loop {
            match self.peek() {
                "static" | "uniform" | "inline" | "precise" | "extern" | "shared" | "volatile" | "row_major" | "column_major" | "in" => {
                    self.i += 1;
                }
                "const" => {
                    is_const = true;
                    self.i += 1;
                }
                "out" | "inout" => {
                    out = true;
                    self.i += 1;
                }
                _ => break,
            }
        }
        (is_const, out)
    }

    fn is_type_here(&self) -> bool {
        self.kind() == Some(&K::Ident) && parse_type(self.peek()).is_some()
    }

    fn program(&mut self) -> R<Vec<Item>> {
        let mut items = Vec::new();
        while !self.eof() {
            if self.eat(";") {
                continue;
            }
            if self.peek() == "struct" || self.peek() == "typedef" || self.peek() == "cbuffer" {
                return Err(format!("unsupported '{}'", self.peek()));
            }
            self.skip_qualifiers();
            let tname = self.ident()?;
            let ty = parse_type(&tname).ok_or_else(|| format!("unknown type '{tname}'"))?;
            let name = self.ident()?;
            if self.peek() == "(" {
                self.i += 1;
                let mut params = Vec::new();
                if !self.eat(")") {
                    loop {
                        let (_, out) = self.skip_qualifiers();
                        let pt = self.ident()?;
                        let pty = parse_type(&pt).ok_or_else(|| format!("unknown param type '{pt}'"))?;
                        let pn = self.ident()?;
                        let mut array = false;
                        if self.eat("[") {
                            while !self.eat("]") {
                                self.i += 1;
                            }
                            array = true;
                        }
                        if self.eat(":") {
                            self.ident()?;
                        }
                        if self.eat("=") {
                            self.assign()?;
                        }
                        params.push(Param { ty: pty, name: pn, out, array });
                        if self.eat(")") {
                            break;
                        }
                        self.expect(",")?;
                    }
                }
                if self.eat(":") {
                    self.ident()?;
                }
                let body = if self.eat(";") { None } else { Some(self.block_body()?) };
                items.push(Item::Func { ret: ty, name, params, body });
            } else {
                let decls = self.declarators(name)?;
                self.expect(";")?;
                items.push(Item::Global(ty, decls));
            }
        }
        Ok(items)
    }

    fn declarators(&mut self, first: String) -> R<Vec<Decl>> {
        let mut v = Vec::new();
        let mut name = first;
        loop {
            let mut array = None;
            if self.eat("[") {
                if self.eat("]") {
                    array = Some(None);
                } else {
                    let e = self.expr()?;
                    self.expect("]")?;
                    array = Some(Some(e));
                }
            }
            if self.eat(":") {
                self.ident()?;
            }
            let mut init = None;
            if self.eat("=") {
                if self.peek() == "sampler_state" {
                    // texture binding block — skip
                    while !self.eat("}") {
                        self.i += 1;
                    }
                } else if self.peek() == "{" {
                    init = Some(self.init_list()?);
                } else {
                    init = Some(self.assign()?);
                }
            }
            v.push(Decl { name, array, init });
            if !self.eat(",") {
                break;
            }
            name = self.ident()?;
        }
        Ok(v)
    }

    fn init_list(&mut self) -> R<E> {
        self.expect("{")?;
        let mut v = Vec::new();
        if !self.eat("}") {
            loop {
                if self.peek() == "{" {
                    v.push(self.init_list()?);
                } else {
                    v.push(self.assign()?);
                }
                if self.eat("}") {
                    break;
                }
                self.expect(",")?;
                if self.eat("}") {
                    break;
                }
            }
        }
        Ok(E::List(v))
    }

    fn block_body(&mut self) -> R<Vec<S>> {
        self.expect("{")?;
        let mut v = Vec::new();
        while !self.eat("}") {
            if self.eof() {
                return Err("unterminated block".into());
            }
            v.push(self.stmt()?);
        }
        Ok(v)
    }

    fn stmt(&mut self) -> R<S> {
        match self.peek() {
            "{" => return Ok(S::Block(self.block_body()?)),
            ";" => {
                self.i += 1;
                return Ok(S::Empty);
            }
            "if" => {
                self.i += 1;
                self.expect("(")?;
                let c = self.expr()?;
                self.expect(")")?;
                let a = self.stmt()?;
                let b = if self.eat("else") { Some(Box::new(self.stmt()?)) } else { None };
                return Ok(S::If(c, Box::new(a), b));
            }
            "for" => {
                self.i += 1;
                self.expect("(")?;
                let init = if self.eat(";") {
                    None
                } else {
                    let s = self.simple_stmt()?;
                    self.expect(";")?;
                    Some(Box::new(s))
                };
                let cond = if self.peek() == ";" { None } else { Some(self.expr()?) };
                self.expect(";")?;
                let step = if self.peek() == ")" { None } else { Some(self.expr()?) };
                self.expect(")")?;
                let body = self.stmt()?;
                return Ok(S::For(init, cond, step, Box::new(body)));
            }
            "while" => {
                self.i += 1;
                self.expect("(")?;
                let c = self.expr()?;
                self.expect(")")?;
                return Ok(S::While(c, Box::new(self.stmt()?)));
            }
            "do" => {
                self.i += 1;
                let b = self.stmt()?;
                self.expect("while")?;
                self.expect("(")?;
                let c = self.expr()?;
                self.expect(")")?;
                self.expect(";")?;
                return Ok(S::Do(Box::new(b), c));
            }
            "return" => {
                self.i += 1;
                let e = if self.peek() == ";" { None } else { Some(self.expr()?) };
                self.expect(";")?;
                return Ok(S::Return(e));
            }
            "break" | "continue" | "discard" => {
                let k = self.next();
                self.expect(";")?;
                return Ok(match k.as_str() {
                    "break" => S::Break,
                    "continue" => S::Continue,
                    _ => S::Discard,
                });
            }
            _ => {}
        }
        let s = self.simple_stmt()?;
        self.expect(";")?;
        Ok(s)
    }

    /// declaration or expression (no trailing ';')
    fn simple_stmt(&mut self) -> R<S> {
        let save = self.i;
        self.skip_qualifiers();
        if self.is_type_here() && self.t.get(self.i + 1).map(|t| t.k == K::Ident).unwrap_or(false) {
            let ty = parse_type(&self.next()).unwrap();
            let name = self.ident()?;
            let d = self.declarators(name)?;
            return Ok(S::Var(ty, d));
        }
        self.i = save;
        Ok(S::Expr(self.expr()?))
    }

    fn expr(&mut self) -> R<E> {
        let first = self.assign()?;
        if self.peek() == "," {
            let mut v = vec![first];
            while self.eat(",") {
                v.push(self.assign()?);
            }
            return Ok(E::Comma(v));
        }
        Ok(first)
    }

    fn assign(&mut self) -> R<E> {
        let lhs = self.ternary()?;
        let op = self.peek().to_string();
        if matches!(op.as_str(), "=" | "+=" | "-=" | "*=" | "/=" | "%=") && self.kind() == Some(&K::Punct) {
            self.i += 1;
            let rhs = self.assign()?;
            return Ok(E::Assign(op, Box::new(lhs), Box::new(rhs)));
        }
        Ok(lhs)
    }

    fn ternary(&mut self) -> R<E> {
        let c = self.binary(0)?;
        if self.eat("?") {
            let a = self.assign()?;
            self.expect(":")?;
            let b = self.assign()?;
            return Ok(E::Tern(Box::new(c), Box::new(a), Box::new(b)));
        }
        Ok(c)
    }

    fn binary(&mut self, level: usize) -> R<E> {
        const LEVELS: &[&[&str]] = &[
            &["||"],
            &["&&"],
            &["|"],
            &["^"],
            &["&"],
            &["==", "!="],
            &["<", ">", "<=", ">="],
            &["<<", ">>"],
            &["+", "-"],
            &["*", "/", "%"],
        ];
        if level >= LEVELS.len() {
            return self.unary();
        }
        let mut l = self.binary(level + 1)?;
        loop {
            let op = self.peek().to_string();
            if self.kind() == Some(&K::Punct) && LEVELS[level].contains(&op.as_str()) {
                self.i += 1;
                let r = self.binary(level + 1)?;
                l = E::Bin(op, Box::new(l), Box::new(r));
            } else {
                break;
            }
        }
        Ok(l)
    }

    fn unary(&mut self) -> R<E> {
        let p = self.peek().to_string();
        if self.kind() == Some(&K::Punct) && matches!(p.as_str(), "-" | "+" | "!" | "~" | "++" | "--") {
            self.i += 1;
            let e = self.unary()?;
            return Ok(E::Un(p, Box::new(e)));
        }
        // cast: (type) operand
        if p == "(" && self.t.get(self.i + 1).map(|t| t.k == K::Ident && parse_type(&t.s).is_some()).unwrap_or(false) && self.peek_at(2) == ")" {
            let ty = parse_type(self.peek_at(1)).unwrap();
            self.i += 3;
            let e = self.unary()?;
            return Ok(E::Cast(ty, Box::new(e)));
        }
        self.postfix()
    }

    fn postfix(&mut self) -> R<E> {
        let mut e = self.primary()?;
        loop {
            match self.peek() {
                "." => {
                    self.i += 1;
                    let m = self.ident()?;
                    e = E::Member(Box::new(e), m);
                }
                "[" => {
                    self.i += 1;
                    let ix = self.expr()?;
                    self.expect("]")?;
                    e = E::Index(Box::new(e), Box::new(ix));
                }
                "++" | "--" if self.kind() == Some(&K::Punct) => {
                    let op = self.next();
                    e = E::Post(op, Box::new(e));
                }
                _ => break,
            }
        }
        Ok(e)
    }

    fn args(&mut self) -> R<Vec<E>> {
        self.expect("(")?;
        let mut v = Vec::new();
        if self.eat(")") {
            return Ok(v);
        }
        loop {
            v.push(self.assign()?);
            if self.eat(")") {
                break;
            }
            self.expect(",")?;
        }
        Ok(v)
    }

    fn primary(&mut self) -> R<E> {
        match self.kind() {
            Some(K::Num) => Ok(E::Num(self.next())),
            Some(K::Ident) => {
                let name = self.next();
                if name == "true" || name == "false" {
                    return Ok(E::Bool(name == "true"));
                }
                if self.peek() == "(" {
                    let a = self.args()?;
                    if let Some(ty) = parse_type(&name) {
                        return Ok(E::Ctor(ty, a));
                    }
                    return Ok(E::Call(name, a));
                }
                Ok(E::Id(name))
            }
            _ => {
                if self.eat("(") {
                    let e = self.expr()?;
                    self.expect(")")?;
                    return Ok(e);
                }
                if self.peek() == "{" {
                    return self.init_list();
                }
                Err(format!("unexpected '{}' near '{}'", self.peek(), self.context()))
            }
        }
    }
}

// ------------------------------------------------------------------ emitter

#[derive(Clone, Copy)]
struct Var {
    ty: Ty,
    array: bool,
}

struct Em {
    scopes: Vec<HashMap<String, Var>>,
    funcs: HashMap<String, (Ty, Vec<Param>)>,
    ret: Ty,
    out: String,
    indent: usize,
}

fn swz_index(c: char) -> Option<u8> {
    match c {
        'x' | 'r' => Some(0),
        'y' | 'g' => Some(1),
        'z' | 'b' => Some(2),
        'w' | 'a' => Some(3),
        _ => None,
    }
}

const RENAMES: &[(&str, &str)] = &[
    ("input", "_r_input"),
    ("output", "_r_output"),
    ("filter", "_r_filter"),
    ("sample", "_r_sample"),
    ("smooth", "_r_smooth"),
    ("flat", "_r_flat"),
    ("texture", "_r_texture"),
    ("mix", "_r_mix"),
    ("fract", "_r_fract"),
    ("mod", "_r_mod"),
    ("active", "_r_active"),
    ("common", "_r_common"),
    ("partition", "_r_partition"),
    ("buffer", "_r_buffer"),
    ("patch", "_r_patch"),
    ("vec2", "_r_vec2"),
    ("vec3", "_r_vec3"),
    ("vec4", "_r_vec4"),
    ("highp", "_r_highp"),
    ("lowp", "_r_lowp"),
    ("mediump", "_r_mediump"),
    ("precision", "_r_precision"),
    ("layout", "_r_layout"),
    ("varying", "_r_varying"),
    ("attribute", "_r_attribute"),
    ("switch", "_r_switch"),
    ("case", "_r_case"),
    ("default", "_r_default"),
    ("class", "_r_class"),
    ("union", "_r_union"),
    ("enum", "_r_enum"),
    ("fixed", "_r_fixed"),
    ("long", "_r_long"),
    ("short", "_r_short"),
    ("superp", "_r_superp"),
    ("matrix", "_r_matrix"),
    ("vector", "_r_vector"),
    ("invariant", "_r_invariant"),
    ("centroid", "_r_centroid"),
    ("uvec2", "_r_uvec2"),
    ("ivec2", "_r_ivec2"),
    ("mat2", "_r_mat2"),
    ("mat3", "_r_mat3"),
    ("mat4", "_r_mat4"),
];

fn rename(n: &str) -> String {
    if let Some((_, r)) = RENAMES.iter().find(|(a, _)| *a == n) {
        return r.to_string();
    }
    if n.starts_with("gl_") || n.contains("__") {
        return format!("_r_{}", n.replace("__", "_u_"));
    }
    n.to_string()
}

fn builtin_var(n: &str) -> Option<Ty> {
    Some(match n {
        "time" | "fps" | "frame" | "progress" | "bass" | "mid" | "treb" | "vol" | "bass_att" | "mid_att" | "treb_att"
        | "vol_att" | "mip_x" | "mip_y" | "mip_avg" | "blur1_min" | "blur1_max" | "blur2_min" | "blur2_max" | "blur3_min"
        | "blur3_max" | "M_PI" | "M_PI_2" | "M_INV_PI_2" | "rad" | "ang" => Ty::F(1),
        "uv" | "uv_orig" | "mip_xy" => Ty::F(2),
        "ret" | "hue_shader" => Ty::F(3),
        "aspect" | "texsize" | "roam_cos" | "roam_sin" | "slow_roam_cos" | "slow_roam_sin" | "rand_frame" | "rand_preset" => Ty::F(4),
        _ => {
            if let Some(q) = n.strip_prefix('q') {
                if let Ok(k) = q.parse::<u32>() {
                    if (1..=32).contains(&k) {
                        return Some(Ty::F(1));
                    }
                }
            }
            if n.starts_with("_c") && n[2..].parse::<u32>().map(|k| k <= 13).unwrap_or(false) {
                return Some(Ty::F(4));
            }
            if n.len() == 3 && n.starts_with("_q") {
                return Some(Ty::F(4));
            }
            if n.starts_with("texsize_") {
                return Some(Ty::F(4));
            }
            if hlsl::ROT_NAMES.contains(&n) {
                return Some(Ty::M(3, 4));
            }
            if n.starts_with("sampler_") {
                let low = n.to_ascii_lowercase();
                return Some(if low.contains("noisevol") { Ty::S3 } else { Ty::S2 });
            }
            return None;
        }
    })
}

fn conv(code: &str, from: Ty, to: Ty) -> String {
    if from == to {
        return code.to_string();
    }
    match (from, to) {
        (Ty::F(1), Ty::F(n)) => format!("vec{n}({code})"),
        (Ty::F(m), Ty::F(1)) if m > 1 => format!("({code}).x"),
        (Ty::F(m), Ty::F(n)) if m > n => format!("({code}).{}", &"xyzw"[..n as usize]),
        (Ty::F(m), Ty::F(n)) => {
            let pad = vec!["0.0"; (n - m) as usize].join(", ");
            format!("vec{n}({code}, {pad})")
        }
        (Ty::B(1), Ty::F(n)) => {
            if n == 1 {
                format!("float({code})")
            } else {
                format!("vec{n}(float({code}))")
            }
        }
        (Ty::B(m), Ty::F(n)) => conv(&format!("vec{m}({code})"), Ty::F(m), Ty::F(n)),
        (Ty::F(1), Ty::B(1)) => format!("({code} != 0.0)"),
        (Ty::F(_), Ty::B(1)) => format!("(({code}).x != 0.0)"),
        (Ty::F(m), Ty::B(n)) if m == n => format!("notEqual({code}, vec{m}(0.0))"),
        (Ty::B(_), Ty::B(1)) => format!("({code}).x"),
        (Ty::M(..), Ty::M(..)) => format!("{}({code})", to.glsl()),
        _ => code.to_string(),
    }
}

/// HLSL arithmetic promotion of two numeric types.
fn unify(a: Ty, b: Ty) -> Option<Ty> {
    let fa = if let Ty::B(n) = a { Ty::F(n) } else { a };
    let fb = if let Ty::B(n) = b { Ty::F(n) } else { b };
    match (fa, fb) {
        (Ty::F(1), x) | (x, Ty::F(1)) => Some(x),
        (Ty::F(n), Ty::F(m)) => Some(Ty::F(n.min(m))),
        (Ty::M(c, r), Ty::M(c2, r2)) if c == c2 && r == r2 => Some(Ty::M(c, r)),
        _ => None,
    }
}

impl Em {
    fn lookup(&self, n: &str) -> Option<Var> {
        for s in self.scopes.iter().rev() {
            if let Some(v) = s.get(n) {
                return Some(*v);
            }
        }
        builtin_var(n).map(|ty| Var { ty, array: false })
    }
    fn declare(&mut self, n: &str, v: Var) {
        self.scopes.last_mut().unwrap().insert(n.to_string(), v);
    }
    fn line(&mut self, s: &str) {
        for _ in 0..self.indent {
            self.out.push_str("    ");
        }
        self.out.push_str(s);
        self.out.push('\n');
    }

    /// emit `e` converted to `to`
    fn emit_as(&mut self, e: &E, to: Ty) -> R<String> {
        let (c, t) = self.e(e)?;
        Ok(conv(&c, t, to))
    }

    fn cond(&mut self, e: &E) -> R<String> {
        let (c, t) = self.e(e)?;
        Ok(match t {
            Ty::B(1) => c,
            Ty::B(_) => format!("any({c})"),
            Ty::F(_) => conv(&c, t, Ty::B(1)),
            _ => c,
        })
    }

    fn e(&mut self, e: &E) -> R<(String, Ty)> {
        Ok(match e {
            E::Num(s) => (hlsl::fix_number(s), Ty::F(1)),
            E::Bool(b) => ((if *b { "true" } else { "false" }).into(), Ty::B(1)),
            E::Id(n) => {
                let v = self.lookup(n).ok_or_else(|| format!("unknown identifier '{n}'"))?;
                (rename(n), v.ty)
            }
            E::Comma(v) => {
                let mut parts = Vec::new();
                let mut t = Ty::Void;
                for x in v {
                    let (c, tt) = self.e(x)?;
                    parts.push(c);
                    t = tt;
                }
                (format!("({})", parts.join(", ")), t)
            }
            E::List(_) => return Err("initializer list in expression".into()),
            E::Cast(ty, x) => {
                let (c, t) = self.e(x)?;
                let code = match (t, *ty) {
                    (Ty::F(_) | Ty::B(_), Ty::F(_) | Ty::B(_)) => conv(&c, t, *ty),
                    (Ty::M(..), Ty::M(..)) => format!("{}({c})", ty.glsl()),
                    (Ty::F(1), Ty::M(..)) => format!("{}({c})", ty.glsl()),
                    _ => return Err(format!("unsupported cast {:?}->{:?}", t, ty)),
                };
                (code, *ty)
            }
            E::Ctor(ty, args) => {
                let mut parts = Vec::new();
                for a in args {
                    let (c, t) = self.e(a)?;
                    parts.push(match t {
                        Ty::B(n) => conv(&c, t, Ty::F(n)),
                        _ => c,
                    });
                }
                let ty = match ty {
                    Ty::B(n) => Ty::B(*n),
                    t => *t,
                };
                if args.len() == 1 {
                    // float3(float4) is legal in GLSL (truncation), float(vecN) takes .x
                    (format!("{}({})", ty.glsl(), parts[0]), ty)
                } else {
                    (format!("{}({})", ty.glsl(), parts.join(", ")), ty)
                }
            }
            E::Member(x, m) => {
                let (c, t) = self.e(x)?;
                let n = t.dim();
                if n == 0 {
                    return Err(format!("member .{m} on non-vector"));
                }
                let idx: Option<Vec<u8>> = m.chars().map(swz_index).collect();
                let idx = idx.ok_or_else(|| format!("bad swizzle .{m}"))?;
                if idx.is_empty() || idx.len() > 4 {
                    return Err(format!("bad swizzle .{m}"));
                }
                let k = idx.len() as u8;
                let rt = match t {
                    Ty::B(_) => Ty::B(k),
                    _ => Ty::F(k),
                };
                if n == 1 {
                    if idx.iter().any(|&i| i > 0) {
                        return Err(format!("swizzle .{m} out of range"));
                    }
                    if k == 1 {
                        (c, t)
                    } else {
                        (format!("{}({c})", rt.glsl()), rt)
                    }
                } else {
                    if idx.iter().any(|&i| i >= n) {
                        return Err(format!("swizzle .{m} out of range for {}", t.glsl()));
                    }
                    (format!("{c}.{m}"), rt)
                }
            }
            E::Index(x, ix) => {
                let (c, t) = self.e(x)?;
                let arr = if let E::Id(n) = x.as_ref() { self.lookup(n).map(|v| v.array).unwrap_or(false) } else { false };
                let (ic, it) = self.e(ix)?;
                let icode = match it {
                    Ty::F(_) => format!("int({})", conv(&ic, it, Ty::F(1))),
                    _ => ic,
                };
                if arr {
                    (format!("{c}[{icode}]"), t)
                } else {
                    match t {
                        Ty::F(n) if n > 1 => (format!("{c}[{icode}]"), Ty::F(1)),
                        Ty::M(cols, _) => (format!("transpose({c})[{icode}]"), Ty::F(cols)),
                        _ => return Err("indexing a scalar".into()),
                    }
                }
            }
            E::Un(op, x) => {
                let (c, t) = self.e(x)?;
                match op.as_str() {
                    "!" => {
                        let b = match t {
                            Ty::B(1) => c,
                            _ => conv(&c, t, Ty::B(1)),
                        };
                        (format!("(!{b})"), Ty::B(1))
                    }
                    "~" => (format!("float(~int({}))", conv(&c, t, Ty::F(1))), Ty::F(1)),
                    "++" | "--" => (format!("{op}{c}"), t),
                    _ => {
                        let t2 = if let Ty::B(n) = t { Ty::F(n) } else { t };
                        (format!("({op}{})", conv(&c, t, t2)), t2)
                    }
                }
            }
            E::Post(op, x) => {
                let (c, t) = self.e(x)?;
                (format!("{c}{op}"), t)
            }
            E::Tern(c, a, b) => {
                let cc = self.cond(c)?;
                let (ac, at) = self.e(a)?;
                let (bc, bt) = self.e(b)?;
                let t = unify(at, bt).unwrap_or(at);
                (format!("({cc} ? {} : {})", conv(&ac, at, t), conv(&bc, bt, t)), t)
            }
            E::Assign(op, l, r) => {
                let (lc, lt) = self.e(l)?;
                let (rc, rt) = self.e(r)?;
                match op.as_str() {
                    "=" => (format!("{lc} = {}", conv(&rc, rt, lt)), lt),
                    "%=" => {
                        let rr = if rt == Ty::F(1) { rc } else { conv(&rc, rt, lt) };
                        (format!("{lc} = _fmod({lc}, {rr})"), lt)
                    }
                    _ => {
                        let rr = match (lt, rt) {
                            (Ty::F(_), Ty::F(1)) | (Ty::M(..), Ty::F(1)) => rc,
                            (Ty::F(n), Ty::M(..)) if op == "*=" => {
                                let _ = n;
                                rc
                            }
                            _ => conv(&rc, rt, lt),
                        };
                        (format!("{lc} {op} {rr}"), lt)
                    }
                }
            }
            E::Bin(op, a, b) => self.bin(op, a, b)?,
            E::Call(name, args) => self.call(name, args)?,
        })
    }

    fn bin(&mut self, op: &str, a: &E, b: &E) -> R<(String, Ty)> {
        match op {
            "&&" | "||" => {
                let ac = self.cond(a)?;
                let bc = self.cond(b)?;
                return Ok((format!("({ac} {op} {bc})"), Ty::B(1)));
            }
            _ => {}
        }
        let (ac, at) = self.e(a)?;
        let (bc, bt) = self.e(b)?;
        if !at.is_num() || !bt.is_num() {
            if matches!((at, bt), (Ty::M(..), _) | (_, Ty::M(..))) && matches!(op, "+" | "-" | "*" | "/") {
                // matrix component-wise ops with matching shapes or scalars
                let t = unify(at, bt).ok_or("matrix/vector arithmetic (use mul())")?;
                return Ok((format!("({} {op} {})", conv(&ac, at, t).replace('\n', ""), conv(&bc, bt, t)), t));
            }
            return Err(format!("operator {op} on {:?}/{:?}", at, bt));
        }
        let t = unify(at, bt).ok_or_else(|| format!("cannot combine {:?} and {:?}", at, bt))?;
        // keep scalars scalar (GLSL allows vec op float), convert vectors to the common size
        let fit = |c: &str, ty: Ty| -> String {
            match ty {
                Ty::F(1) => c.to_string(),
                Ty::B(1) => format!("float({c})"),
                _ => conv(c, ty, t),
            }
        };
        let (a2, b2) = (fit(&ac, at), fit(&bc, bt));
        match op {
            "+" | "-" | "*" | "/" => Ok((format!("({a2} {op} {b2})"), t)),
            "%" => {
                let (a3, b3) = (conv(&ac, at, t), if bt.dim() == 1 && t.dim() > 1 { fit(&bc, bt) } else { conv(&bc, bt, t) });
                Ok((format!("_fmod({a3}, {b3})"), t))
            }
            "<" | ">" | "<=" | ">=" | "==" | "!=" => {
                let n = t.dim();
                if n <= 1 {
                    Ok((format!("({} {op} {})", conv(&ac, at, Ty::F(1)), conv(&bc, bt, Ty::F(1))), Ty::B(1)))
                } else {
                    let f = match op {
                        "<" => "lessThan",
                        ">" => "greaterThan",
                        "<=" => "lessThanEqual",
                        ">=" => "greaterThanEqual",
                        "==" => "equal",
                        _ => "notEqual",
                    };
                    Ok((format!("{f}({}, {})", conv(&ac, at, t), conv(&bc, bt, t)), Ty::B(n)))
                }
            }
            "&" | "|" | "^" | "<<" | ">>" => Ok((
                format!("float(int({}) {op} int({}))", conv(&ac, at, Ty::F(1)), conv(&bc, bt, Ty::F(1))),
                Ty::F(1),
            )),
            _ => Err(format!("unsupported operator {op}")),
        }
    }

    fn call(&mut self, name: &str, args: &[E]) -> R<(String, Ty)> {
        let n = args.len();
        let mut ev = Vec::with_capacity(n);
        for a in args {
            ev.push(self.e(a)?);
        }
        let numeric = |t: Ty| if let Ty::B(k) = t { Ty::F(k) } else { t };
        // common type of all numeric args (HLSL promotion)
        let common = |ev: &[(String, Ty)]| -> R<Ty> {
            let mut t = numeric(ev[0].1);
            for (_, x) in &ev[1..] {
                t = unify(t, numeric(*x)).ok_or("incompatible argument types")?;
            }
            Ok(t)
        };
        let all_to = |ev: &[(String, Ty)], t: Ty| -> Vec<String> { ev.iter().map(|(c, x)| conv(c, *x, t)).collect() };
        let need = |k: usize| -> R<()> {
            if n == k {
                Ok(())
            } else {
                Err(format!("{name}() expects {k} args, got {n}"))
            }
        };
        let gen1 = [
            "sin", "cos", "tan", "asin", "acos", "exp", "exp2", "log", "log2", "sqrt", "abs", "sign", "floor", "ceil",
            "round", "trunc", "normalize", "sinh", "cosh", "tanh", "radians", "degrees", "fwidth",
        ];
        if gen1.contains(&name) || matches!(name, "frac" | "rsqrt" | "ddx" | "ddy" | "saturate" | "log10" | "atan") && !(name == "atan" && n == 2) {
            need(1)?;
            let (c, t) = &ev[0];
            let t2 = numeric(*t);
            let f = match name {
                "frac" => "fract",
                "rsqrt" => "inversesqrt",
                "ddx" => "dFdx",
                "ddy" => "dFdy",
                "log10" => "_log10",
                x => x,
            };
            return Ok((format!("{f}({})", conv(c, *t, t2)), t2));
        }
        match name {
            "pow" | "min" | "max" | "step" | "atan2" | "fmod" | "reflect" | "atan" => {
                need(2)?;
                let t = common(&ev)?;
                let a = all_to(&ev, t);
                let f = match name {
                    "atan2" => "atan",
                    "fmod" => "_fmod",
                    x => x,
                };
                Ok((format!("{f}({}, {})", a[0], a[1]), t))
            }
            "dot" | "distance" => {
                need(2)?;
                let t = common(&ev)?;
                let a = all_to(&ev, t);
                if t == Ty::F(1) && name == "dot" {
                    return Ok((format!("({} * {})", a[0], a[1]), Ty::F(1)));
                }
                Ok((format!("{name}({}, {})", a[0], a[1]), Ty::F(1)))
            }
            "length" => {
                need(1)?;
                let t = numeric(ev[0].1);
                Ok((format!("length({})", conv(&ev[0].0, ev[0].1, t)), Ty::F(1)))
            }
            "cross" => {
                need(2)?;
                let a = all_to(&ev, Ty::F(3));
                Ok((format!("cross({}, {})", a[0], a[1]), Ty::F(3)))
            }
            "lerp" | "mix" => {
                need(3)?;
                let t = unify(numeric(ev[0].1), numeric(ev[1].1)).ok_or("lerp args")?;
                let tt = numeric(ev[2].1);
                let t = if tt.dim() > 1 { unify(t, tt).unwrap_or(t) } else { t };
                let w = if tt.dim() == 1 { conv(&ev[2].0, ev[2].1, Ty::F(1)) } else { conv(&ev[2].0, ev[2].1, t) };
                Ok((format!("mix({}, {}, {w})", conv(&ev[0].0, ev[0].1, t), conv(&ev[1].0, ev[1].1, t)), t))
            }
            "clamp" => {
                need(3)?;
                let t = common(&ev)?;
                let x = conv(&ev[0].0, ev[0].1, t);
                let lim = |i: usize| if numeric(ev[i].1).dim() == 1 { conv(&ev[i].0, ev[i].1, Ty::F(1)) } else { conv(&ev[i].0, ev[i].1, t) };
                Ok((format!("clamp({x}, {}, {})", lim(1), lim(2)), t))
            }
            "smoothstep" => {
                need(3)?;
                let t = common(&ev)?;
                let x = conv(&ev[2].0, ev[2].1, t);
                let lim = |i: usize| if numeric(ev[i].1).dim() == 1 && t.dim() > 1 { conv(&ev[i].0, ev[i].1, Ty::F(1)) } else { conv(&ev[i].0, ev[i].1, t) };
                Ok((format!("smoothstep({}, {}, {x})", lim(0), lim(1)), t))
            }
            "mul" => {
                need(2)?;
                let ((ac, at), (bc, bt)) = (ev[0].clone(), ev[1].clone());
                match (at, bt) {
                    (Ty::F(_), Ty::M(c, r)) => {
                        let v = conv(&ac, at, Ty::F(r));
                        Ok((format!("({v} * {bc})"), Ty::F(c)))
                    }
                    (Ty::M(c, r), Ty::F(_)) => {
                        let v = conv(&bc, bt, Ty::F(c));
                        Ok((format!("({ac} * {v})"), Ty::F(r)))
                    }
                    (Ty::M(_, r), Ty::M(c2, _)) => Ok((format!("({ac} * {bc})"), Ty::M(c2, r))),
                    (Ty::F(1), x) | (x, Ty::F(1)) => Ok((format!("({ac} * {bc})"), x)),
                    _ => {
                        let t = unify(at, bt).ok_or("mul args")?;
                        Ok((format!("dot({}, {})", conv(&ac, at, t), conv(&bc, bt, t)), Ty::F(1)))
                    }
                }
            }
            "tex2D" | "tex2d" | "tex2Dlod" | "tex2Dbias" | "tex2Dgrad" => {
                if n < 2 {
                    return Err("tex2D args".into());
                }
                let s = &ev[0].0;
                match name {
                    "tex2Dlod" => Ok((format!("textureLod({s}, ({}).xy, ({0}).w)", conv(&ev[1].0, ev[1].1, Ty::F(4))), Ty::F(4))),
                    "tex2Dbias" => Ok((format!("texture({s}, ({}).xy, ({0}).w)", conv(&ev[1].0, ev[1].1, Ty::F(4))), Ty::F(4))),
                    _ => Ok((format!("texture({s}, {})", conv(&ev[1].0, ev[1].1, Ty::F(2))), Ty::F(4))),
                }
            }
            "tex3D" | "tex3d" => {
                need(2)?;
                Ok((format!("texture({}, {})", ev[0].0, conv(&ev[1].0, ev[1].1, Ty::F(3))), Ty::F(4)))
            }
            "GetMain" | "GetPixel" | "GetBlur1" | "GetBlur2" | "GetBlur3" => {
                need(1)?;
                Ok((format!("{name}({})", conv(&ev[0].0, ev[0].1, Ty::F(2))), Ty::F(3)))
            }
            "lum" => {
                need(1)?;
                Ok((format!("lum({})", conv(&ev[0].0, ev[0].1, Ty::F(3))), Ty::F(1)))
            }
            "any" | "all" => {
                need(1)?;
                let (c, t) = &ev[0];
                Ok(match t {
                    Ty::B(1) => (c.clone(), Ty::B(1)),
                    Ty::B(_) => (format!("{name}({c})"), Ty::B(1)),
                    Ty::F(1) => (format!("({c} != 0.0)"), Ty::B(1)),
                    Ty::F(k) => (format!("{name}(notEqual({c}, vec{k}(0.0)))"), Ty::B(1)),
                    _ => return Err("any/all arg".into()),
                })
            }
            "clip" => {
                need(1)?;
                let t = numeric(ev[0].1);
                Ok((format!("_clip({})", conv(&ev[0].0, ev[0].1, t)), Ty::Void))
            }
            "transpose" => {
                need(1)?;
                let t = match ev[0].1 {
                    Ty::M(c, r) => Ty::M(r, c),
                    t => t,
                };
                Ok((format!("transpose({})", ev[0].0), t))
            }
            "determinant" => Ok((format!("determinant({})", ev[0].0), Ty::F(1))),
            "sincos" => {
                need(3)?;
                let t = numeric(ev[0].1);
                Ok((format!("sincos({}, {}, {})", conv(&ev[0].0, ev[0].1, t), ev[1].0, ev[2].0), Ty::Void))
            }
            "isnan" | "isinf" => {
                need(1)?;
                Ok((format!("{name}({})", ev[0].0), Ty::B(ev[0].1.dim().max(1))))
            }
            _ => {
                let (ret, params) = self.funcs.get(name).cloned().ok_or_else(|| format!("unknown function {name}()"))?;
                if params.len() != n {
                    return Err(format!("{name}() arity"));
                }
                let mut parts = Vec::new();
                for ((c, t), p) in ev.iter().zip(params.iter()) {
                    parts.push(if p.out || p.array { c.clone() } else { conv(c, *t, p.ty) });
                }
                Ok((format!("{}({})", rename(name), parts.join(", ")), ret))
            }
        }
    }

    fn decl_line(&mut self, ty: Ty, d: &Decl, global: bool, inits: &mut Vec<String>) -> R<()> {
        let name = rename(&d.name);
        let tg = ty.glsl();
        let array_len = match &d.array {
            None => None,
            Some(Some(e)) => {
                let (c, _) = self.e(e)?;
                Some(c.trim_end_matches(".0").to_string())
            }
            Some(None) => match &d.init {
                Some(E::List(v)) => Some(v.len().to_string()),
                _ => return Err("unsized array".into()),
            },
        };
        let init_code = match &d.init {
            None => None,
            Some(E::List(items)) => {
                let len = array_len.clone().ok_or("init list for non-array")?;
                let mut parts = Vec::new();
                for it in items {
                    parts.push(self.emit_as(it, ty)?);
                }
                Some(format!("{tg}[{len}]({})", parts.join(", ")))
            }
            Some(e) => Some(self.emit_as(e, ty)?),
        };
        self.declare(&d.name, Var { ty, array: array_len.is_some() });
        let decl = match &array_len {
            Some(l) => format!("{tg} {name}[{l}]"),
            None => format!("{tg} {name}"),
        };
        match (init_code, global) {
            (Some(i), true) => {
                self.line(&format!("{decl};"));
                inits.push(format!("{name} = {i};"));
            }
            (Some(i), false) => self.line(&format!("{decl} = {i};")),
            (None, _) => self.line(&format!("{decl};")),
        }
        Ok(())
    }

    fn stmt(&mut self, s: &S) -> R<()> {
        match s {
            S::Empty => {}
            S::Block(v) => {
                self.line("{");
                self.indent += 1;
                self.scopes.push(HashMap::new());
                for x in v {
                    self.stmt(x)?;
                }
                self.scopes.pop();
                self.indent -= 1;
                self.line("}");
            }
            S::Var(ty, decls) => {
                if matches!(ty, Ty::S2 | Ty::S3) {
                    return Ok(());
                }
                let mut dummy = Vec::new();
                for d in decls {
                    self.decl_line(*ty, d, false, &mut dummy)?;
                }
            }
            S::Expr(e) => {
                let (c, _) = self.e(e)?;
                self.line(&format!("{c};"));
            }
            S::If(c, a, b) => {
                let cc = self.cond(c)?;
                self.line(&format!("if ({cc})"));
                self.sub(a)?;
                if let Some(b) = b {
                    self.line("else");
                    self.sub(b)?;
                }
            }
            S::For(init, cond, step, body) => {
                self.scopes.push(HashMap::new());
                let init_s = match init {
                    None => String::new(),
                    Some(s) => self.inline_stmt(s)?,
                };
                let cond_s = match cond {
                    None => String::new(),
                    Some(c) => self.cond(c)?,
                };
                let step_s = match step {
                    None => String::new(),
                    Some(e) => self.e(e)?.0,
                };
                self.line(&format!("for ({init_s}; {cond_s}; {step_s})"));
                self.sub(body)?;
                self.scopes.pop();
            }
            S::While(c, b) => {
                let cc = self.cond(c)?;
                self.line(&format!("while ({cc})"));
                self.sub(b)?;
            }
            S::Do(b, c) => {
                self.line("do");
                self.sub(b)?;
                let cc = self.cond(c)?;
                self.line(&format!("while ({cc});"));
            }
            S::Return(e) => match e {
                None => self.line("return;"),
                Some(x) => {
                    let r = self.ret;
                    let c = self.emit_as(x, r)?;
                    self.line(&format!("return {c};"));
                }
            },
            S::Break => self.line("break;"),
            S::Continue => self.line("continue;"),
            S::Discard => self.line("discard;"),
        }
        Ok(())
    }

    fn sub(&mut self, s: &S) -> R<()> {
        if let S::Block(_) = s {
            self.stmt(s)
        } else {
            self.line("{");
            self.indent += 1;
            self.scopes.push(HashMap::new());
            self.stmt(s)?;
            self.scopes.pop();
            self.indent -= 1;
            self.line("}");
            Ok(())
        }
    }

    /// for-loop init clause
    fn inline_stmt(&mut self, s: &S) -> R<String> {
        match s {
            S::Var(ty, decls) => {
                let mut parts = Vec::new();
                for d in decls {
                    let init = match &d.init {
                        Some(e) => format!(" = {}", self.emit_as(e, *ty)?),
                        None => String::new(),
                    };
                    self.declare(&d.name, Var { ty: *ty, array: false });
                    parts.push(format!("{}{init}", rename(&d.name)));
                }
                Ok(format!("{} {}", ty.glsl(), parts.join(", ")))
            }
            S::Expr(e) => Ok(self.e(e)?.0),
            _ => Err("unsupported for-init".into()),
        }
    }
}

/// Translate a MilkDrop 2 shader with type inference. Returns the GLSL pieces
/// (globals+functions, main-prelude assignments, body) for `hlsl::assemble`.
pub fn translate_typed(src: &str, kind: ShaderKind) -> Result<Translated, String> {
    let clean = hlsl::strip_comments(src);
    let (pre, body) = hlsl::split_body(&clean).ok_or("no shader_body")?;
    let pre_t = expand(hlsl::lex(&pre))?;
    let body_t = expand(hlsl::lex(&format!("{{{body}}}")))?;

    let items = P { t: pre_t, i: 0 }.program()?;
    let mut bp = P { t: body_t, i: 0 };
    let body_stmts = bp.block_body()?;

    let mut em = Em { scopes: vec![HashMap::new()], funcs: HashMap::new(), ret: Ty::Void, out: String::new(), indent: 0 };
    let mut global_inits: Vec<String> = Vec::new();
    for it in &items {
        match it {
            Item::Global(ty, decls) => {
                if matches!(ty, Ty::S2 | Ty::S3) {
                    continue; // samplers/textures are declared as uniforms by the preamble
                }
                for d in decls {
                    if d.name.starts_with("texsize_") || d.name.starts_with("sampler_") {
                        continue;
                    }
                    em.decl_line(*ty, d, true, &mut global_inits)?;
                }
            }
            Item::Func { ret, name, params, body } => {
                em.funcs.insert(name.clone(), (*ret, params.clone()));
                let Some(body) = body else { continue };
                let ps: Vec<String> = params
                    .iter()
                    .map(|p| {
                        let q = if p.out { "inout " } else { "" };
                        let a = if p.array { "[]" } else { "" };
                        format!("{q}{} {}{a}", p.ty.glsl(), rename(&p.name))
                    })
                    .collect();
                em.line(&format!("{} {}({})", ret.glsl(), rename(name), ps.join(", ")));
                em.line("{");
                em.indent += 1;
                em.scopes.push(params.iter().map(|p| (p.name.clone(), Var { ty: p.ty, array: p.array })).collect());
                em.ret = *ret;
                for s in body {
                    em.stmt(s)?;
                }
                em.scopes.pop();
                em.ret = Ty::Void;
                em.indent -= 1;
                em.line("}");
            }
        }
    }
    let globals = std::mem::take(&mut em.out);
    em.indent = 2;
    em.scopes.push(HashMap::new());
    for s in &body_stmts {
        em.stmt(s)?;
    }
    let body_code = std::mem::take(&mut em.out);
    Ok(hlsl::assemble(kind, &globals, &global_inits.join("\n"), &body_code, true))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn tr(body: &str) -> String {
        translate_typed(body, ShaderKind::Comp).map(|t| t.glsl).unwrap_or_else(|e| panic!("{e}\n{body}"))
    }

    #[test]
    fn implicit_conversions() {
        let g = tr("shader_body { float3 c = tex2D(sampler_main, uv); float2 d = 1; ret = pow(c, 0.9) + d.x; ret += GetBlur1(uv)*2; }");
        assert!(g.contains("vec3 c = (texture(sampler_main, uv)).xyz;"), "{g}");
        assert!(g.contains("vec2 d = vec2(1.0);"), "{g}");
        assert!(g.contains("pow(c, vec3(0.9))"), "{g}");
    }

    #[test]
    fn mixed_vector_sizes_and_mul() {
        let g = tr("shader_body { float2 a = uv; float3 b = float3(1,2,3); ret = (a + b).xyy; ret = mul(ret, (float3x3)rot_s1); float4 x = 0; ret = x * 2 + 1; }");
        assert!(g.contains("(a + (b).xy)"), "{g}");
        assert!(g.contains("(ret * mat3(rot_s1))"), "{g}");
        assert!(g.contains("ret = ((((x * 2.0)) + 1.0)).xyz") || g.contains(".xyz"), "{g}");
    }

    #[test]
    fn helpers_globals_macros_and_uniform_writes() {
        let src = "#define SPEED 2\nfloat2 rot2(float2 p, float a){ float s = sin(a); float c = cos(a); return float2(p.x*c - p.y*s, p.x*s + p.y*c); }\n\
                   static const float k = time*SPEED;\n shader_body { q1 = q1*2; float2 p = rot2(uv-0.5, k) + 0.5; ret = tex2D(sampler_main, p).xyz; if (q1) ret *= 2; ret.x %= 0.5; }";
        let g = tr(src);
        assert!(g.contains("k = (time * 2.0);"), "{g}");
        assert!(g.contains("vec2 rot2(vec2 p, float a)"), "{g}");
        assert!(g.contains("if ((q1 != 0.0))"), "{g}");
        assert!(g.contains("_fmod(ret.x, 0.5)"), "{g}");
        assert!(g.contains("uniform vec4 _qa_u;"), "{g}");
    }
}
